---
title: "Self-hosting: example local dashboard for `cloudbridge-hub metrics`"
labels: ["self-hosting", "enhancement", "good first issue", "help wanted", "difficulty: beginner", "priority: low"]
milestone: "0.5"
area: Self-hosting
difficulty: beginner
---

## Context

`cloudbridge-hub metrics --textfile …` writes aggregate gauges in Prometheus text format (no ids, names or locations).
An example of graphing them locally would help operators.

## Acceptance criteria

- [ ] An example node_exporter textfile-collector setup (cron or timer on the host) in the docs.
- [ ] An importable dashboard JSON under `deploy/examples/` covering disk, queues, cache usage, connector heartbeat age,
      certificate expiry and backup age.
- [ ] A reminder that metrics stay on the LAN.

## Pointers

- `hub/cloudbridge_hub/metrics.py`
