<!-- Posted only with the project owner's approval. -->

# Contributors wanted for CloudBridge (Kotlin, Swift, Python, docs, translations)

CloudBridge is a self-hosted, privacy-first bridge between Apple Photos on a Mac and Android phones. It has just been
released as open source (AGPL-3.0-only) as a Public Beta. It is a small project with one maintainer today, and we are
looking for people who want to help shape it early.

## Where you can help

| If you know… | You could work on… |
|---|---|
| **Kotlin / Jetpack Compose** | Accessibility of the photo grid and viewer, translations scaffolding, tablet and foldable polish, reproducible builds, F-Droid metadata |
| **Swift / macOS** | Connector reliability, documented-framework research for new read-only modules, packaging and signing docs |
| **Python / FastAPI** | amd64 results on real hardware, fuzzing of the hub's parsers, scheduled encrypted backups, a screenshot generator on top of the synthetic developer environment (`make dev-up`) |
| **Docker / self-hosting** | Testing on NAS devices and mini PCs, install guides, health checks |
| **Security** | Threat-model review, property-based tests, key attestation research |
| **Writing and languages** | Onboarding docs, troubleshooting, translations of the app |

Issues are labelled by area and by difficulty (`difficulty: beginner`, `intermediate`, `advanced`), with
`good first issue` and `help wanted` where they fit.

## What to expect

- Every pull request gets a technical review; security-sensitive changes also get a security review.
- Contributions use the Developer Certificate of Origin (`git commit -s`), not a CLA.
- Everything is developed and tested with synthetic data. You never need to share or use your own photos.
- There is no paid work or bounty. Honest credit in the changelog and contributor list.
- CloudBridge is not affiliated with or endorsed by Apple or Google.

## Start here

`https://github.com/ft-dev-org/cloudbridge-oss`: read `CONTRIBUTING.md` and `DEVELOPMENT.md`, pick an issue, and say hello
in Discussions.
