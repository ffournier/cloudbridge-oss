#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

# Creates the CloudBridge PROJECT release-signing key (Android APK Signature Scheme v2/v3).
# Run by the project maintainer only, on a trusted machine. The passwords are typed into keytool's own prompt and
# never appear on the command line, in the shell history or in this script. See docs/signing.md.
#
#   tools/release-key/create-release-key.sh [--dir DIR]
#
# Default DIR: ~/.cloudbridge-release-signing (created with mode 700). The script refuses to write inside a Git
# working tree, so the key can never be committed by accident.
set -euo pipefail

DIR="${HOME}/.cloudbridge-release-signing"
if [[ "${1:-}" == "--dir" ]]; then DIR="${2:?--dir needs a path}"; fi

ALIAS="cloudbridge-release"
STORE="${DIR}/cloudbridge-release.p12"
DNAME="CN=CloudBridge Release Signing, OU=Releases, O=CloudBridge Project"

command -v keytool >/dev/null || { echo "keytool not found (install a JDK 17+)" >&2; exit 2; }
# Fail closed: without git the working-tree check below cannot be made.
command -v git >/dev/null || { echo "git not found: it is needed to check that ${DIR} is outside any Git working tree" >&2; exit 2; }

# Every check runs before anything is created. DIR may not exist yet: check its nearest existing ancestor.
probe="${DIR}"
while [[ ! -d "${probe}" ]]; do
  parent="$(dirname "${probe}")"
  [[ "${parent}" != "${probe}" ]] || break
  probe="${parent}"
done
if git -C "${probe}" rev-parse --is-inside-work-tree >/dev/null 2>&1; then
  echo "refusing: ${DIR} is inside a Git working tree" >&2
  exit 2
fi
if [[ -e "${STORE}" ]]; then
  echo "refusing: ${STORE} already exists (rotation is a different procedure, see docs/signing.md)" >&2
  exit 2
fi

# Owner-only permissions for everything created from here on (directory, keystore, certificate).
umask 077
mkdir -p "${DIR}"
chmod 700 "${DIR}"

echo "Creating ${STORE} (RSA 4096, valid 30 years). keytool will now ask for a NEW keystore password twice."
echo "Use a long random passphrase from your password manager; it is also the key password (PKCS12)."
keytool -genkeypair -v \
  -storetype PKCS12 -keystore "${STORE}" \
  -alias "${ALIAS}" -keyalg RSA -keysize 4096 -sigalg SHA256withRSA \
  -validity 10950 -dname "${DNAME}"
chmod 600 "${STORE}"

echo
echo "Public certificate fingerprint (publish this in docs/signing.md and in every release note):"
keytool -list -v -storetype PKCS12 -keystore "${STORE}" -alias "${ALIAS}" | grep -E "SHA256:" || true
keytool -exportcert -rfc -storetype PKCS12 -keystore "${STORE}" -alias "${ALIAS}" -file "${DIR}/cloudbridge-release-cert.pem"
echo "Public certificate written to ${DIR}/cloudbridge-release-cert.pem (safe to publish)."
echo "NEXT: make the encrypted offline backups described in docs/signing.md before signing any release."
