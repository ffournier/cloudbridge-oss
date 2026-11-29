# Founding Contributors program

CloudBridge 0.4.1 is the project's first public release, and it has one maintainer today. The Founding Contributors
program recognises the first **25 people** whose work makes the project better in a lasting way. It is about credit
and voice, not rewards.

## What a Founding Contributor receives

- **all-contributors listing** in [CONTRIBUTORS.md](../../CONTRIBUTORS.md) with the right contribution types (as for
  every contributor).
- **A "Founding Contributor" badge**: a marker next to the name in the "Founding Contributors" table in
  CONTRIBUTORS.md, with the slot number and the qualifying contribution.
- **Release-notes credit**: named by GitHub handle in the release notes of the release that ships the contribution,
  and listed once in a "Founding Contributors" section of the release notes when slot 25 is filled.
- **Named in the monthly community thread**: a GitHub Discussions thread where direction, open module proposals and
  review priorities are discussed. The project uses no external chat.

That is the full list. There is **no money, no bounty, no swag, no tokens and no NFTs**, now or later. Being a
Founding Contributor gives no special merge rights; roles follow [GOVERNANCE.md](../../GOVERNANCE.md).

## Who qualifies

A slot is awarded for **one** of the following, after maintainer review:

1. **A merged, non-trivial pull request that passed review.** It changes behaviour, adds tests, fixes a real bug,
   adds or materially improves a guide, or adds a translation once translation scaffolding exists. It went through
   the normal review rules in [CONTRIBUTING.md](../../CONTRIBUTING.md), including the DCO sign-off.
2. **Sustained triage.** Over at least four weeks: reproducing reports with synthetic data, labelling, finding
   duplicates and answering Q&A threads in Discussions with accepted answers. As a guide, at least ten useful triage
   actions.
3. **Sustained documentation or testing.** Over at least four weeks: several merged documentation changes, or device
   and platform test reports that land in the docs (for example the device test matrix, #18, or native amd64
   results, #7).

**One slot per person**, whatever the number of contributions. People who already hold a project role at launch (the
project lead) are not eligible.

## Anti-gaming rules

- **Trivial changes do not qualify on their own.** Typo fixes, whitespace, link updates, formatting or renames do not
  count, unless they are substantial (for example a full proofreading pass of a guide that the maintainer agrees
  materially improves it).
- **Splitting does not help.** Several small PRs that together amount to one trivial change count as one.
- **Generated content must be understood.** Contributions produced with tools are welcome when the author
  understands, tests and can explain them in review. Bulk-generated PRs that the author cannot explain are closed and
  do not count.
- **Quality over volume.** The maintainer decides whether a contribution qualifies and writes a one-line reason in the
  tracking table. Disagreement goes to a reply in the tracking discussion; the project lead's decision is final.
- **No real personal data.** A contribution that includes real photos, names, places, calendar entries, contacts or
  tokens is not accepted and does not count (CONTRIBUTING.md, ground rule 2).
- **Code of Conduct applies.** A slot can be withdrawn for a Code of Conduct violation; the slot then stays empty
  rather than being reassigned.
- **No buying or trading slots**, and no sock-puppet accounts. Suspected abuse is reviewed by the project lead.

## How it is tracked (public)

The "Founding Contributors" table in [CONTRIBUTORS.md](../../CONTRIBUTORS.md) is updated by a maintainer in the same
pull request that adds the person through all-contributors.

- Slots are numbered in the order contributions are confirmed, not the order PRs were opened.
- The table is final once slot 25 is filled; the program then closes and an announcement thanks everyone.
- A pinned Discussion, "Founding Contributors", links the table and is the place to ask whether a contribution
  qualifies.
- People may ask to be listed under a pseudonym or removed at any time ([recognition.md](recognition.md)).

## Where to start

- The [developer quick start](../quickstart.md): a synthetic library in Docker, no Mac or Apple account needed.
- Issues labelled `good first issue` and `help wanted`.
- Contributors who want to go further can follow GOVERNANCE.md from contributor to triager to maintainer of an area
  (hub, Android, connector, deployment, documentation). The program itself grants no permissions.
