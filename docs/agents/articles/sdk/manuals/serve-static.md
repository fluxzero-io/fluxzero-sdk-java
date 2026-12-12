# Serve a frontend or other static files

`io.fluxzero.sdk.web.ServeStatic`

## Purpose

An application can serve its own frontend, such as a single-page app, together with its endpoints. `@ServeStatic`
on an empty class serves the files in a folder over HTTP, with cache headers and a fallback for the routes of the
frontend.

## Serve the frontend

```java
@Component
@ServeStatic
public class Storefront {
}
```

The files are in `src/main/resources/static`. `/` and `/index.html` give `index.html`, and `/about` gives
`about.html`. A path without a file, such as `/products/42`, also gives `index.html`, so the frontend can handle its
own routes. Paths under `/api/` are left to the endpoints.

The cache headers follow the kind of file. HTML is checked again on every request, so a new deployment is seen at
once. A file with a hash in its name, such as `app.3f9a2c1b.js`, may be kept for a year. Other files may be kept for a
day.

| Need | Use |
| --- | --- |
| Files from another folder | `@ServeStatic(resourcePath = "classpath:/storefront")`, or `file:` for the file system |
| Serve them at another path | `@ServeStatic("/shop")` |
| Endpoints at other paths than `/api/` | `@ServeStatic(ignorePaths = {"/api/*", "/webhooks/*"})` |
| No fallback, such as for downloads | `@ServeStatic(fallbackFile = "")`; a missing file gives 404 |
| Keep files without a hash shorter or longer | `@ServeStatic(maxAgeSeconds = 3600)` |

## Edge cases

- **A missing file gives `index.html`.** With the fallback, a request for a missing image or script gets
  `index.html` with status 200. Turn the fallback off when the folder is not a single-page app.
- **Keep endpoints out of the served paths.** An endpoint outside the `ignorePaths` can get the fallback instead of
  its own response, depending on the order in which the classes are registered. Put endpoints under `/api/`, or
  add their paths to `ignorePaths`.
- **Requests are messages too.** Every file request is a web request that the application handles, like a request
  to an endpoint.

## Do not

| Do not | Use instead |
| --- | --- |
| Write an endpoint that reads and returns files | `@ServeStatic` |
| Put endpoints at paths that `@ServeStatic` also serves | Endpoints under `/api/`, or `ignorePaths` |
| Set long cache headers on HTML yourself | The standard headers; give files that change a hash in their name |

## Types

```java
import io.fluxzero.sdk.web.ServeStatic;
import org.springframework.stereotype.Component;
```

## More

Endpoints are in `/docs/sdk/manuals/web`. Clean URLs, ETags and serving from a `@SocketEndpoint` are in
`/docs/sdk/web/advanced-transport`.
