# Security Policy

## Supported versions

There are no versioned releases. Only the current `main` branch is supported, and a fix goes there.

| Version | Supported |
|---------|-----------|
| `main` | Yes |
| Any older commit or fork | No |

## Reporting a vulnerability

Report it privately, through GitHub: open the repository's **Security** tab and choose
[**Report a vulnerability**](https://github.com/kenzosameshima/payment-pipeline/security/advisories/new). If GitHub does not offer
that, open an issue that only asks for a private way to report a security problem, and say nothing about the problem in it.

Please say:

- which commit you looked at, and which service or file;
- what an attacker needs, and what they get;
- how to reproduce it, against the local stack.

This project is maintained on a best-effort basis. Expect an acknowledgement within 7 days, and an assessment with a plan, or the
reason why nothing will change, after that. Please give the fix a chance to reach `main` before you publish. There is no bug bounty.

**Do not put in a public issue, pull request or discussion:** how to exploit a vulnerability, tokens, private keys, passwords,
personal data, or logs that contain any of them. If a secret of yours became public, revoke it first: deleting the text does not
take it back.

## How the system is protected

| Area | Control |
|------|---------|
| HTTP APIs | Every service is an OAuth2 resource server that verifies a signed JWT: signature, issuer, audience, expiry and subject. A route that no `AccessRules` entry allows is denied ([ADR 0004](docs/adr/0004-http-authentication.md)) |
| Money | The order service prices an order from its own price table; a client does not say what something costs |
| Databases | Each service has its own database and a user that reads and writes rows but owns nothing. The journal, the prices, the order items, the operators' interventions, the refund requests, the stock changes and the status histories are protected by triggers that refuse changes ([ADR 0009](docs/adr/0009-least-privilege.md)) |
| Broker | `SASL_SSL` with a SCRAM-SHA-256 user per service, and ACLs that say which topics each may write and read ([`kafka/setup.sh`](kafka/setup.sh)) |
| Containers | The services run as an unprivileged user, on images whose Alpine packages are upgraded at build time |
| CI | Gitleaks scans the history for secrets, CodeQL analyses the Java code, and Trivy scans the dependencies (blocking on fixable `HIGH`/`CRITICAL` and running an advisory pass for unfixed ones, with time-boxed exceptions in [`.trivyignore.yaml`](.trivyignore.yaml)), the Dockerfiles and the built images, on every pull request, on `main` and weekly ([`security.yml`](.github/workflows/security.yml)). Actions are pinned to commits |
| Updates | Dependabot proposes minor and patch updates of actions, Maven dependencies and images. Major upgrades are done by hand |

## Development only

The stack in `docker-compose.yml` is for working on the code on your own machine. **Do not deploy it as it is.** The following are
known and are not vulnerabilities to report:

- The passwords in the Compose files and the development configuration are public. A deployment takes its own from a secret store.
- `scripts/dev-token.sh` makes a key pair in `.dev-keys/` and mints tokens of any identity and scope with it. A deployment trusts a
  real identity provider instead.
- `scripts/dev-certs.sh` makes a local certificate authority and the broker's certificate in `.dev-certs/`. A deployment brings its own.
- `provider-simulator` stands in for an external payment provider. It requires an API key, whose development default is public in
  `docker-compose.yml`, keeps everything in memory and is not meant for production.
- The ports that Compose publishes on the host are bound to `127.0.0.1` only. Inside the Compose network, HTTP between the services
  and the connections to the databases are not encrypted.
- The observability pages (Grafana, Prometheus, Jaeger) and Redpanda Console ask for no login. They listen on `127.0.0.1` only.
