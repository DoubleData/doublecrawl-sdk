# Security policy

## Supported versions

Security fixes go into the latest 0.x release of each SDK; older releases get none. Check that the issue is
still there in the latest release before reporting it.

## Keys in errors

Errors keep the HTTP library's exception as their cause (`__cause__` in Python, `getPrevious()` in PHP), and
that exception's request carries the `Authorization` header, so do not serialize those into logs or error
trackers.

## Reporting a vulnerability

Please do not open a public issue. Report it privately through GitHub: on this repository, open
**Security → Report a vulnerability**
([direct link](https://github.com/doubledata/doublecrawl-sdk/security/advisories/new)).

This covers the six SDKs in this repository. For a vulnerability in the DoubleCrawl service or console, use the
same form: we route it to the right team.

Include the SDK and version, what an attacker can do, and the steps to reproduce it. Never include a real API
key or Billing API key; if one was exposed, revoke it in the [console](https://app.doublecrawl.com) first.

We aim to acknowledge within 3 business days, keep you posted while we fix it, and credit you in the advisory
unless you prefer otherwise.
