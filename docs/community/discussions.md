# GitHub Discussions: category guide

Discussions are for conversation; issues are for actionable, agreed work. When a discussion produces a concrete task,
a triager opens an issue and links it.

| Category | Format | Use it for | Do not use it for |
|---|---|---|---|
| **Announcements** | Announcement (maintainers post) | Releases, security advisories after disclosure, governance changes | Questions (reply in a Q&A thread instead) |
| **Q&A** | Question / answer (mark the answer) | Installation and usage questions, "is this expected?" | Bug reports with a reproduction (open an issue) |
| **Ideas** | Open discussion | Feature ideas before they are concrete enough for an issue, UX suggestions | Vulnerabilities (see SECURITY.md) |
| **Show and tell** | Open discussion | Your setup (hardware, VPN, foldable), scripts, translations in progress | Screenshots with real personal content |
| **Module proposals** | Open discussion | Early design talk for new modules (Drive, Notes, Mail, …) before filing a *Module proposal* issue | Anything requiring private Apple APIs or Apple credentials (out of scope) |

## Etiquette

- Follow the [Code of Conduct](../../CODE_OF_CONDUCT.md).
- Never post tokens, pairing links with codes, `.env` contents with real addresses you consider private, real photos,
  calendar entries, contacts or locations. Use synthetic data and documentation addresses such as `192.0.2.10`.
- Search before posting; add to an existing thread when it is the same question.
- Security issues are never discussed here before disclosure: use **Report a vulnerability** on the Security tab.

## For triagers

- Answer or redirect Q&A threads within a week when possible; mark the accepted answer.
- Convert a discussion to an issue only when it has a clear problem statement and acceptance criteria.
- Lock threads that drift into personal data or Code of Conduct violations, and hide the offending content.
