"""One-off withdrawal of the reviewed 2.29.20 publication; no SDK build or release."""
import hashlib
import json
import os
import subprocess
import sys
import tempfile
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET

METADATA = {'common': '037847ac80d481cc745efbd1aea3695117b7cb511f041b19728f8c4355cc20dc',
 'sdk': '06a9b7c66135a5e0bde941e9a3a38f9e39f5bb483b09508ae7260bfcc5918ac7',
 'fluxzero-sdk-java': '25cd6a538f951463b272f36bfd7db7e4779764c8537eb1c63b34dcf50461946b',
 'fluxzero-bom': '9d4db8f956f86ee43e4ea3cde796334f4fe051182dece8f990011b1aaf78906b',
 'test-server': 'a606f5c83f8d2a3780bb2251870e801cb776f8ff149f33cdce7c0ae69bbbad11',
 'proxy': '9d0243c53c223da3e2617ddabc8ed8af7bcae2ec5e8e122280296641f1d4e4fe'}
IMAGES = {'fluxzero-proxy': {'previous': 'sha256:7a714ab9c6a68b9814bd6caf8511205025eafaf6f7be52f70bf010e9fc561d28',
                    'withdrawn': 'sha256:313cfd3bb35c03560a280e46ce7ded3a910085378cae8def6e7f77e16fbe1731',
                    'versions': {1697790903: 'sha256:313cfd3bb35c03560a280e46ce7ded3a910085378cae8def6e7f77e16fbe1731',
                                 1697790816: 'sha256:15789ab31e7caf96758f4b2be77a55e23b5d0b884d00ce0b88a888c2177ce9cc',
                                 1697790812: 'sha256:3bb943c42d7085105f36cbd45bf65c79577993414530b09dc14f81cb7d7c5ea6'}},
 'fluxzero-test': {'previous': 'sha256:be09bbfe3103ddfe4ed6b0d0466bf56a8d91ec979606c9bdac44b18b67fdac89',
                   'withdrawn': 'sha256:6fe2613106b2cf572c9b8f68e33e23e698bf1d58b3520fdd2faea44c953565f7',
                   'versions': {1697785831: 'sha256:6fe2613106b2cf572c9b8f68e33e23e698bf1d58b3520fdd2faea44c953565f7',
                                1697785745: 'sha256:c883f3fdcd40d851e6de4de835a4313a5f6cdb302a2ce0ee878492c4002bfa0f',
                                1697785744: 'sha256:0d65a165a4e15df656f63bd3c9e5e291dc5d7032a571e036b1c92f381d511881'}}}


def request(url, token=None, method='GET', data=None):
    headers = {'User-Agent': 'Fluxzero-release-maintenance/1.0'}
    if token:
        headers['Authorization'] = 'Bearer ' + token
    if data is not None:
        headers['Content-Type'] = 'application/xml'
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    with urllib.request.urlopen(req, timeout=60) as response:
        return response.read()


def oidc(audience):
    url = os.environ['ACTIONS_ID_TOKEN_REQUEST_URL'] + '&audience=' + urllib.parse.quote(audience, safe='')
    token = json.loads(request(url, os.environ['ACTIONS_ID_TOKEN_REQUEST_TOKEN']))['value']
    print('::add-mask::' + token, flush=True)
    return token


def metadata():
    token = oidc('https://packages.fluxzero.io/publish/maven')
    snapshots = {}
    for artifact, digest in METADATA.items():
        url = f'https://packages.fluxzero.io/publish/maven/io/fluxzero/{artifact}/maven-metadata.xml'
        body = request(url, token)
        assert hashlib.sha256(body).hexdigest() == digest, f'{artifact}: origin changed'
        xml = ET.fromstring(body)
        assert xml.findtext('artifactId') == artifact
        versions = [v.text for v in xml.findall('versioning/versions/version')]
        assert '2.29.20' not in versions and '2.29.19' in versions and '1.292.75' in versions
        assert xml.findtext('versioning/latest') == xml.findtext('versioning/release') == '2.29.19'
        snapshots[artifact] = (url, body)
    for artifact, (url, body) in snapshots.items():
        # Normal publishing repairs HTTP/custom metadata, derives all four
        # checksums, purges the five URLs, and queues authoritative index rebuilds.
        request(url, token, 'PUT', body)
        public = url.replace('/publish/maven/', '/maven/')
        assert request(public) == body
        for algorithm in ['md5', 'sha1', 'sha256', 'sha512']:
            assert request(public + '.' + algorithm).decode().strip() == hashlib.new(algorithm, body).hexdigest()
        print(f'{artifact}: origin, public metadata, and four checksums verified', flush=True)


def crane(*args, **kwargs):
    return subprocess.check_output(['crane', *args], text=True, **kwargs).strip()


def version_url(image, version):
    package = urllib.parse.quote('fluxzero-sdk-java/' + image, safe='')
    return f'https://api.github.com/orgs/fluxzero-io/packages/container/{package}/versions/{version}'


def images():
    gh = os.environ['GH_TOKEN']
    with tempfile.TemporaryDirectory() as config:
        os.environ['DOCKER_CONFIG'] = config
        crane('auth', 'login', 'ghcr.io', '-u', os.environ['GITHUB_ACTOR'], '--password-stdin', input=gh)
        token = oidc('https://cloud.fluxzero.io')
        crane('auth', 'login', 'registry.fluxzero.io', '-u', 'github-actions', '--password-stdin', input=token)
        channels = []
        for image, expected in IMAGES.items():
            for registry in ['ghcr.io/fluxzero-io/fluxzero-sdk-java', 'registry.fluxzero.io/958e1ee2f6c64facbc7765026a9a6e09']:
                repository = registry + '/' + image
                assert crane('digest', repository + ':2.29.19') == expected['previous']
                assert crane('digest', repository + ':latest') in [expected['previous'], expected['withdrawn']]
                maintenance = crane('digest', repository + ':1.x')
                channels.append((repository, expected['previous'], maintenance))
            repository = 'ghcr.io/fluxzero-io/fluxzero-sdk-java/' + image
            manifest = json.loads(crane('manifest', repository + '@' + expected['withdrawn']))
            children = {entry['digest'] for entry in manifest['manifests']}
            assert children == set(expected['versions'].values()) - {expected['withdrawn']}
            previous = json.loads(crane('manifest', repository + '@' + expected['previous']))
            assert not children.intersection(entry['digest'] for entry in previous['manifests'])
            for version, digest in expected['versions'].items():
                value = json.loads(request(version_url(image, version), gh))
                assert value['name'] == digest
                allowed = {'2.29.20', 'latest'} if digest == expected['withdrawn'] else set()
                assert set(value['metadata']['container']['tags']) <= allowed
        for repository, previous, maintenance in channels:
            crane('tag', repository + '@' + previous, 'latest')
            assert crane('digest', repository + ':latest') == previous
            assert crane('digest', repository + ':1.x') == maintenance
            print(repository + ': latest restored to 2.29.19; 1.x preserved', flush=True)
        for image, expected in IMAGES.items():
            for version, digest in expected['versions'].items():
                url = version_url(image, version)
                value = json.loads(request(url, gh))
                assert value['name'] == digest
                assert set(value['metadata']['container']['tags']) <= {'2.29.20'}
                request(url, gh, 'DELETE')
                try:
                    request(url, gh)
                except urllib.error.HTTPError as error:
                    assert error.code == 404
                else:
                    raise AssertionError('Deleted version still exists')
                print(f'{image}: deleted and verified GHCR version {version}', flush=True)
        # Use the normal registry API only; a policy refusal is reported, not bypassed.
        for image, expected in IMAGES.items():
            target = 'registry.fluxzero.io/958e1ee2f6c64facbc7765026a9a6e09/' + image
            assert crane('digest', target + ':2.29.20') == expected['withdrawn']
            result = subprocess.run(['crane', 'delete', target + '@' + expected['withdrawn']],
                                    text=True, capture_output=True)
            if result.returncode:
                assert 'Registry delete is disabled by policy' in result.stderr, result.stderr
                print(f'{image}: fixed 2.29.20 tag remains; registry DELETE is disabled by policy', flush=True)
            else:
                check = subprocess.run(['crane', 'digest', target + ':2.29.20'], text=True, capture_output=True)
                assert check.returncode != 0 and 'MANIFEST_UNKNOWN' in check.stderr, check.stderr
                print(f'{image}: fixed 2.29.20 tag removed through registry API', flush=True)


if __name__ == '__main__':
    assert os.environ.get('GITHUB_REPOSITORY') == 'fluxzero-io/fluxzero-sdk-java'
    assert os.environ.get('GITHUB_REF') == 'refs/heads/ops/withdraw-sdk-2.29.20'
    {'metadata': metadata, 'images': images}[sys.argv[1]]()
