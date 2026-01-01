## Summary

<!-- What does this change and why? Link the issue: "Closes #123". -->

## Component(s)

- [ ] Hub
- [ ] Android app
- [ ] Mac connector
- [ ] Deployment (`deploy/`, compose, Dockerfile)
- [ ] CI / repository
- [ ] Documentation only

## Test evidence

<!-- Commands you ran and their results; devices / OS versions used. Screenshots only from synthetic data. -->

- [ ] Hub: `python -m pytest -q` (platform: arm64 / amd64)
- [ ] Android: `./gradlew testDebugUnitTest :core:edit:test lint`
- [ ] Connector: `swift test --package-path bridge`
- [ ] New or changed behaviour is covered by tests
- [ ] Manually tested on: <!-- device / OS -->

## Security checklist

- [ ] This PR does **not** touch a security-sensitive path listed in CONTRIBUTING.md, **or** it is labelled `security`
      and the description explains which invariants are affected and why they still hold.
- [ ] No new HTTP client, trust manager or TLS configuration outside the existing pinned clients.
- [ ] No secrets, keys, tokens or keystores added; no signing material.
- [ ] New dependencies are pinned (versions and hashes) and their licences are compatible with AGPL-3.0-only.
- [ ] GitHub Actions added or changed are pinned by full commit SHA.
- [ ] No write action to Apple Photos (or other Apple data) is introduced.

## Privacy checklist

- [ ] No real photos, file names, locations, calendar entries, contacts, identifiers or tokens in code, tests,
      fixtures, screenshots or this description.
- [ ] Nothing new is written to logs except allow-listed, content-free fields.
- [ ] New tables or columns storing asset ids have tombstone triggers and purge hooks (`tests/test_invariants.py` passes).
- [ ] Photo-derived routes stay behind the visibility gate; the Hidden album stays isolated.
- [ ] No telemetry, analytics or third-party network calls.

## Developer Certificate of Origin

- [ ] Every commit is signed off (`git commit -s`) and I have the right to submit this work under AGPL-3.0-only.
