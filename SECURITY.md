# Security Policy

## Reporting a vulnerability

Please report vulnerabilities privately via GitHub:
**[Security → Report a vulnerability](https://github.com/SeCherkasov/SkerrySSH/security/advisories/new)**
(private vulnerability reporting is enabled for this repository).

Please do **not** open a public issue for anything security-sensitive. You will get an
acknowledgement as soon as possible; this is a small project without a dedicated security
team, so please allow a few days.

## Supported versions

Skerry is pre-1.0. Only the **latest release** receives security fixes; older releases are
not patched — upgrade to the latest version.

## Audit status

**The cryptography in Skerry has not been independently audited.** The design uses
established primitives and libraries — libsodium (Argon2id, XChaCha20-Poly1305),
BouncyCastle, Nimbus SRP-6a — rather than custom crypto, but the way they are composed has
not been reviewed by an external party. Treat the zero-knowledge claims below as design
goals verified by the project's own tests, not by a third-party audit.

## Cryptography overview

- **Vault (at rest)**: the master password is stretched with Argon2id
  (m=64 MiB, t=3, p=1); records are encrypted with XChaCha20-Poly1305 (libsodium).
  The master password and derived keys never leave the device.
- **Sync (optional, self-hosted)**: authKey/dataKey split; the server stores only
  ciphertext (the wrapped `dataKey`, encrypted records) and sync metadata. Clients
  authenticate with SRP-6a — the server stores a verifier, the password is never
  transmitted. Sessions use JWT.
- **Teams**: sharing is end-to-end encrypted via sealed-envelope invitations; the server
  cannot read shared records.
- **AI**: per-host policies control whether anything may be sent to a cloud provider;
  see [AI and privacy](README.md#ai-and-privacy) in the README.

## Record metadata

Record IDs, types, sizes, timestamps, device IDs and deletion flags are visible.
On unlock the vault re-seals readable legacy SSH pins and terminal histories with
keyed identifiers. Update all clients and the server together. Older clients still
use the original addresses and may retain obsolete trust decisions. Upgraded clients
merge authenticated legacy pins by version and device ID and retain revocation
markers to prevent an old copy from restoring a deleted pin. Historical server
records and backups can still contain the original addresses.

## Transport (self-hosted sync server)

The sync server speaks **plain HTTP** — it has no built-in TLS. Terminate TLS with a
reverse proxy (Caddy, nginx, Traefik) in front of it for any deployment reachable beyond
`localhost`. `docker-compose.yml` binds the published port to `127.0.0.1` for exactly this
reason: nothing is exposed until you put a proxy in front or deliberately widen the binding.

What is and isn't protected without TLS:

- **Protected regardless of transport** — the password (SRP-6a never transmits it), vault
  contents (the server only ever holds ciphertext), and the dataKey (wrapped/sealed, never
  sent in the clear). SRP's M2 authenticates the server to the client.
- **Exposed over plain `http://`** — JWTs and sync metadata (record types, sizes,
  timestamps, device ids) are readable by a network eavesdropper, and an active
  man-in-the-middle can steal a session token. The admin token also crosses the wire in the
  clear on the admin endpoints.

Clients require HTTPS and WSS for sync, sharing and AI providers outside loopback,
including saved connections. Use the final endpoint directly, without redirects.
Keep the operator console behind an administrative access boundary.

If the server sits behind a reverse proxy, set `SKERRY_TRUSTED_PROXIES` to the proxy's IP so
per-IP rate limits key on the real client address (from `X-Forwarded-For`) instead of the
proxy's — see `server/.env.example`.

## Data retention

Disabling a sync category stops transfers and leaves prior copies in place.
Encrypted trash expires after 30 days, with cleanup when the vault opens.
Deletion markers, offline copies and backups have separate lifetimes. TOML exports
are plaintext and must be removed separately. The local security log keeps up to
50 events in plaintext. Revoke exposed credentials at their source.

## Threat model

Skerry is designed to protect against:

- **Theft of data at rest** — the vault is encrypted; without the master password the
  data is unreadable (assuming a strong master password).
- **A compromised or curious sync server** — the server sees ciphertext, metadata and
  an SRP-6a verifier; it cannot decrypt vault records or recover the password.
- **Network eavesdropping on sync credentials** — SRP-6a never transmits the password.

Skerry does **not** protect against:

- **A compromised device** — malware, a keylogger, or an attacker with access to your
  unlocked session can read whatever you can.
- **Weak master passwords** — Argon2id slows down brute force but cannot make a guessable
  password safe. There is **no recovery**: a lost master password means lost data.
- **Malicious or compromised remote hosts** — a server you connect to sees everything you
  send in that session.
- **Secrets you deliberately send to a cloud AI** — the Permissive policy disables
  redaction; Balanced redaction is best-effort pattern matching, not a guarantee.

Also note: desktop installers are currently not code-signed (macOS builds are not
notarized). Verify downloads against the `SHA256SUMS.txt` attached to each release:
`sha256sum -c --ignore-missing SHA256SUMS.txt`.
