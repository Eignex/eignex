<p align="center">
  <a href="https://eignex.com/">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset="https://raw.githubusercontent.com/Eignex/.github/refs/heads/main/profile/banner-white.svg">
      <source media="(prefers-color-scheme: light)" srcset="https://raw.githubusercontent.com/Eignex/.github/refs/heads/main/profile/banner.svg">
      <img alt="Eignex" src="https://raw.githubusercontent.com/Eignex/.github/refs/heads/main/profile/banner.svg" style="max-width: 100%; width: 22em;">
    </picture>
  </a>
</p>

# Eignex

[![Build](https://github.com/eignex/eignex/actions/workflows/build.yml/badge.svg)](https://github.com/eignex/eignex/actions/workflows/build.yml)
[![License](https://img.shields.io/github/license/eignex/eignex)](https://github.com/eignex/eignex/blob/main/LICENSE)

An HTTP API for constrained decisions, streaming statistics, and learning from
outcomes. The server is a thin layer: modelling, solving and learning happen in
the Eignex libraries, and requests use their JSON formats unchanged.

| Library | What it provides |
| --- | --- |
| [Combo](https://github.com/Eignex/combo) | Model definitions, contextual bandits and Bayesian optimization ([guide](https://github.com/Eignex/combo/blob/main/docs/guide.md)) |
| [Klause](https://github.com/Eignex/klause) | Constraint solving and the native `problem` format ([docs](https://github.com/Eignex/klause/tree/main/docs)) |
| [Kumulant](https://github.com/Eignex/kumulant) | Streaming statistics and online models |

The [API reference](docs/api.md) lists the routes and shows how each library's
format appears in a request.

## Quick start

Run `./gradlew run` (Gradle provisions JDK 25), or use Docker:

```sh
docker build -t eignex .
docker run --rm -p 8080:8080 eignex
```

Create a model that minimizes worker count while meeting the current load, then
ask for a decision:

```sh
curl -sS http://127.0.0.1:8080/v1/models -H 'Content-Type: application/json' -d '{
  "space": {
    "variables": {"workers": {"int": [1, 8]}},
    "context": {"load": {"int": [1, 8]}},
    "constraints": {"capacity": {"ge": [{"ref": "workers"}, {"ref": "load"}]}}
  },
  "objective": {"minimize": "workers"}
}'

curl -sS http://127.0.0.1:8080/v1/models/<id>/recommend \
  -H 'Content-Type: application/json' -d '{"given": {"load": 3}}'
```

The result is `workers: 3`. Set `EIGNEX_SERVER_HOST` and `EIGNEX_SERVER_PORT` to
change the address (default `127.0.0.1:8080`, or `0.0.0.0:8080` in the image).
[Configuration](docs/api.md#configuration) lists the other limits.

## Development

The build depends on a pinned Combo snapshot. Pass `-Pcombo.local` to build against
a sibling `../combo` checkout, or `-Pcombo.local=<path>` for another location.
