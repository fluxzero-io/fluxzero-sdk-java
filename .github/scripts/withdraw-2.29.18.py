"""One-off withdrawal of the reviewed 2.29.18 publication; no SDK build or release."""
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

METADATA = {
    'common': 'bfaa56e5334e232efc67b4a3f996ac384e73cf32d48d311541007d8bef306b24',
    'sdk': 'd5b874331a0852d4ad8bc4b1509d5dd26437a9013e4957feb10ea263eaa9baef',
    'fluxzero-sdk-java': '11693d1758e57c61ee9e617c8ba2580be4ceb029494fb999ca57f180287f72cc',
    'fluxzero-bom': '21b92a58313b3e77ac5ca60b1401d8cd7853c079f775061ab87fa727b7ca703b',
    'test-server': 'fd170675085b307f7cff1c0e1143e4a359eed05d6c4c3794734143e8a07a6d2c',
    'proxy': 'a33765064c9f6635ce0ac3af47c2eac2ae6529584342ee91876ff42a1219ac7c',
}
IMAGES = {
    'fluxzero-proxy': {
        'previous': 'sha256:b14d37d579d6fbb54819820e9c96bf90f9dff87c40840006fc3c2a79c1b77059',
        'withdrawn': 'sha256:f8d9210963c47a5db0f8bdf75689ea4d6263ad97aee85a4c4b5e5a1abeaa7d4e',
        'versions': {
            1664973963: 'sha256:f8d9210963c47a5db0f8bdf75689ea4d6263ad97aee85a4c4b5e5a1abeaa7d4e',
            1664973863: 'sha256:b2e4aa5e07f1ef939be567bd2b599ccfbaf7add6e46e9e0e98016a6363d456be',
            1664973858: 'sha256:b5a09d40639650c658a0b74b8c7ecf48cd63fe5864ff04f18364c092d1e00433',
        },
    },
    'fluxzero-test': {
        'previous': 'sha256:2e2379c078705a0d6136d9c0407bebe4bed463369b4d5f3260b6934be5021f15',
        'withdrawn': 'sha256:077adfd09685e4c9bfb804f89801ede2a71a42ada964bd30f8a5b2978135a494',
        'versions': {
            1664968537: 'sha256:077adfd09685e4c9bfb804f89801ede2a71a42ada964bd30f8a5b2978135a494',
            1664968424: 'sha256:654756100e81c3b14dc0442467e3a10ca2a6250f7373e8f6dfced17555ebcfc4',
            1664968410: 'sha256:e6c33154af69c14390e42af40072159f2982efb1fba3c49f43544e7a61f1d8a4',
        },
    },
}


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
        assert '2.29.18' not in versions and '1.292.74' in versions and len(versions) == 754
        assert xml.findtext('versioning/latest') == xml.findtext('versioning/release') == '2.29.17'
        snapshots[artifact] = (url, body)
    for artifact, (url, body) in snapshots.items():
        # Identical republishing repairs HTTP/custom metadata, derives all four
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
                assert crane('digest', repository + ':2.29.17') == expected['previous']
                assert crane('digest', repository + ':latest') in [expected['previous'], expected['withdrawn']]
                maintenance = crane('digest', repository + ':1.x')
                assert maintenance == crane('digest', repository + ':1.292.74')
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
                allowed = {'2.29.18', 'latest'} if digest == expected['withdrawn'] else set()
                assert set(value['metadata']['container']['tags']) <= allowed
        for repository, previous, maintenance in channels:
            crane('tag', repository + '@' + previous, 'latest')
            assert crane('digest', repository + ':latest') == previous
            assert crane('digest', repository + ':1.x') == maintenance
            print(repository + ': latest restored to 2.29.17; 1.x preserved', flush=True)
        for image, expected in IMAGES.items():
            for version, digest in expected['versions'].items():
                url = version_url(image, version)
                value = json.loads(request(url, gh))
                assert value['name'] == digest
                assert set(value['metadata']['container']['tags']) <= {'2.29.18'}
                request(url, gh, 'DELETE')
                try:
                    request(url, gh)
                except urllib.error.HTTPError as error:
                    assert error.code == 404
                else:
                    raise AssertionError('Deleted version still exists')
                print(f'{image}: deleted and verified GHCR version {version}', flush=True)
        # Fluxzero registry DELETE is intentionally denied by policy. This job
        # restores its channel through ordinary push permission and does not
        # bypass that separate administrative deletion boundary.


if __name__ == '__main__':
    assert os.environ.get('GITHUB_REPOSITORY') == 'fluxzero-io/fluxzero-sdk-java'
    assert os.environ.get('GITHUB_REF') == 'refs/heads/ops/withdraw-sdk-2.29.18'
    {'metadata': metadata, 'images': images}[sys.argv[1]]()
