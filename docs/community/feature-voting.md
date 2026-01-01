# Feature voting

Ideas are collected and voted on in **GitHub Discussions → Ideas**. Votes help maintainers see what matters to users;
they do not override the project's scope rules or security review.

## How to propose and vote

1. Search Ideas first. If your idea exists, upvote the discussion (the arrow on the opening post) and add your use case
   as a comment. Please do not post "+1" comments.
2. Otherwise start a new discussion in **Ideas** with: the problem, who has it, what you would like to happen, and
   anything you have tried. One idea per discussion.
3. New modules (Drive, Notes, Mail, …) can start in Ideas and move to **Module proposals** once there is a design.
4. Never include personal data, real photos or screenshots with real content.

Votes count once per GitHub account. Upvotes on the opening post are the measure; reactions on comments are not.

## Monthly triage

Once a month a maintainer or triager:

1. Sorts open Ideas by upvotes (Discussions "Top" view) and reviews the top 10 plus anything new with clear value.
2. For each, records one outcome as a comment and label on the discussion:
   - **Accepted:** converted into an issue (`enhancement`, area and difficulty labels, a milestone if someone will work
     on it) and linked; the discussion is marked answered.
   - **Needs design:** moved to Module proposals or an issue with `status: needs design`.
   - **Not now:** in scope but no capacity; stays open for votes.
   - **Declined:** out of scope (for example needs Apple credentials, private APIs, a cloud service, or weakens a
     security guarantee), with the reason; the discussion is closed.
3. Posts a short summary in Announcements ("Ideas triage: accepted X, Y; declined Z because …").

High vote counts raise priority among in-scope ideas. They do not create deadlines or commitments, and accepted ideas
appear in [ROADMAP.md](../../ROADMAP.md) only as themes.

## For maintainers: setting up the category

`tools/github/bootstrap.sh` lists the Discussions categories to create (Announcements, Q&A, Ideas, Show and tell,
Module proposals). Ideas should use the open discussion format with upvotes enabled (GitHub's default for discussion
categories). The issue template chooser links to Ideas (`.github/ISSUE_TEMPLATE/config.yml`).
