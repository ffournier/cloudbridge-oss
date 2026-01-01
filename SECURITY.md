# Security policy

CloudBridge handles private photos, calendars and contacts. We take reports seriously and are grateful for them.

## Supported versions

| Version | Supported |
|---|---|
| 0.4.x (Public Beta) | Yes: security fixes are released as 0.4.z |
| < 0.4 | No (never publicly released) |

During the beta only the latest 0.4.z release receives fixes. From 1.0 the two most recent minor releases will be
supported.

## Reporting a vulnerability

Please report vulnerabilities **privately** through GitHub's **Report a vulnerability** button on this repository's
**Security** tab (GitHub private vulnerability reporting), or directly at
<https://github.com/ft-dev-org/cloudbridge-oss/security/advisories/new>. This is the only reporting channel; the
project has no security email address. Do not open a public issue, discussion or pull request.

- Do not include real photos, tokens, calendar entries, contacts or other personal data. A description and a
  reproduction with synthetic data are enough (see [docs/testing.md](docs/testing.md)).
- Tell us the component and version (hub, Android app, Mac connector, deployment files), and the impact you see.

## What to expect

| Step | Target |
|---|---|
| Acknowledgement of your report | within 3 business days |
| Initial assessment (confirmed or not, severity) | within 10 business days |
| Fix or mitigation for critical and high severity | within 30 days of confirmation |
| Fix for medium and low severity | in the next planned release, at most 90 days |
| Public advisory | when a fix is available, coordinated with you |

These are targets for a small volunteer team, not contractual guarantees. We will keep you informed if we need more
time. We credit reporters in the advisory unless you prefer to stay anonymous. We request CVE identifiers through
GitHub where appropriate.

## Scope

In scope: the code in this repository (hub, Android app, Mac connector, `deploy/` files, CI workflows) and any way to
break the guarantees in [docs/threat-model.md](docs/threat-model.md), in particular:

- reading photos, metadata or module data without a valid token, or after revocation;
- seeing a hidden photo through any ordinary route, cache or the phone's local storage outside the disclosed window;
- opening the Hidden album without the biometric-only key, or finding Hidden album content persisted anywhere;
- relaxing the visibility policy without the phone's biometric confirmation;
- impersonating the hub, bypassing CA pinning or the CA name constraints;
- making CloudBridge modify, delete or hide existing items in Apple Photos, Calendar, Reminders or Contacts;
- leaking file names, locations, identifiers or tokens into logs, metrics or error messages;
- the hub publishing itself on a public or wildcard address despite the checks;
- weaknesses in the encrypted backup format.

Out of scope:

- attacks that need control of the hub host, the Mac user account, or an unlocked and rooted phone;
- the security of the VPN or overlay network used for remote access;
- denial of service from inside the trusted LAN by traffic volume alone;
- the local AI sidecar, which is not in this repository yet and not part of the supported release, and the hub's
  optional `ai` module while it is experimental (reports are still welcome as normal issues if they contain no
  sensitive detail);
- vulnerabilities in third-party dependencies that do not affect CloudBridge (please report them upstream).

## Safe harbour

We will not pursue or support legal action against anyone who, in good faith:

- tests only against their own installation and their own (or synthetic) data;
- avoids privacy violations, data destruction and service disruption for others;
- reports the issue privately and gives us reasonable time to fix it before disclosure;
- does not exploit the issue beyond what is needed to demonstrate it.

If in doubt, ask us first through the private channel.

## No bug bounty

CloudBridge is a volunteer project and does not offer monetary rewards. We will gladly credit you.
