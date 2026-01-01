#!/bin/sh
# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

# CloudBridge host-side exposure check (read-only; docs/install/hub-docker.md).
#
#   ./check-host.sh --preflight [ENV_FILE]   before `docker compose up`: CB_LAN_IP must be a private address
#   ./check-host.sh [CONTAINER]              after start: every published address must be private, never 0.0.0.0/::,
#                                            and the container must not use the host network
#
# It changes nothing. Exit 0 = OK, 2 = refused. `cloudbridge-hub doctor` (inside the container) checks the rest.
set -eu

fail() { echo "FAIL: $*" >&2; exit 2; }

# private_or_fail ADDRESS LABEL: accepts RFC 1918, loopback, link-local, 100.64/10 (Tailscale/Twingate/CGNAT),
# IPv6 loopback, link-local and ULA (fc00::/7). Anything else, including 0.0.0.0 and ::, is refused.
private_or_fail() {
  a=$(printf '%s' "$1" | tr -d '[]' | tr 'A-F' 'a-f')
  case "$a" in
    ""|0.0.0.0|::|0:0:0:0:0:0:0:0) fail "$2 is a wildcard ($1): publish on one private address only" ;;
    *:*)
      case "$a" in
        ::1|fe8?:*|fe9?:*|fea?:*|feb?:*|fc*:*|fd*:*) return 0 ;;
        *) fail "$2 $1 is not a private IPv6 address (want fc00::/7, fe80::/10 or ::1)" ;;
      esac ;;
  esac
  printf '%s' "$a" | awk -F. '
    NF != 4 { exit 1 }
    { for (i = 1; i <= 4; i++) if ($i !~ /^[0-9]+$/ || $i > 255) exit 1 }
    $1 == 10 || $1 == 127 { exit 0 }
    $1 == 172 && $2 >= 16 && $2 <= 31 { exit 0 }
    $1 == 192 && $2 == 168 { exit 0 }
    $1 == 169 && $2 == 254 { exit 0 }
    $1 == 100 && $2 >= 64 && $2 <= 127 { exit 0 }
    { exit 1 }' || fail "$2 $1 is not a private IPv4 address; CloudBridge is LAN/overlay only"
}

env_value() {  # env_value FILE KEY: last KEY=value line, quotes stripped (the file is never sourced)
  sed -n "s/^[[:space:]]*$2[[:space:]]*=[[:space:]]*//p" "$1" | tail -n 1 | sed -e 's/^["'\'']//' -e 's/["'\'']$//'
}

if [ "${1:-}" = "--preflight" ]; then
  f="${2:-$(dirname "$0")/.env}"
  [ -f "$f" ] || fail "no $f (copy cloudbridge.env.example to .env first)"
  lan=$(env_value "$f" CB_LAN_IP)
  [ -n "$lan" ] || fail "CB_LAN_IP is not set in $f"
  private_or_fail "$lan" "CB_LAN_IP"
  data=$(env_value "$f" CB_DATA_PATH)
  ca=$(env_value "$f" CB_CA_OFFLINE_PATH)
  [ -n "$data" ] || fail "CB_DATA_PATH is not set in $f"
  case "$ca/" in "$data"/*) fail "CB_CA_OFFLINE_PATH must be outside CB_DATA_PATH" ;; esac
  if [ -d "$data" ]; then
    mode=$(stat -c %a "$data" 2>/dev/null || stat -f %Lp "$data")
    [ "$mode" = 700 ] || fail "CB_DATA_PATH $data is mode $mode (chmod 700 it)"
  fi
  echo "OK: CB_LAN_IP $lan is private; data and CA key directories are separate"
  exit 0
fi

c="${1:-cloudbridge-hub}"
docker inspect "$c" >/dev/null 2>&1 || fail "container $c not found"
[ "$(docker inspect -f '{{.HostConfig.NetworkMode}}' "$c")" != host ] || \
  fail "$c uses the host network: every host interface would be exposed; use a published LAN address"
ports=$(docker port "$c")
[ -n "$ports" ] || fail "$c publishes no port (nothing to reach)"
echo "$ports" | while read -r line; do
  addr=${line##* -> }
  private_or_fail "${addr%:*}" "published address"
  echo "OK: $line"
done
echo "OK: $c is published on private addresses only"
