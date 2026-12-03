# Contributing

Thanks for helping. Bug reports and pull requests are welcome; for a larger change, open an issue first so we
can agree on the shape.

Found a vulnerability? Don't open an issue; see [SECURITY.md](./SECURITY.md).

## Layout

| Path | What |
| --- | --- |
| `node/`, `python/`, `go/`, `php/`, `ruby/`, `java/` | One SDK each, with its own README, CHANGELOG and LICENSE |
| `examples/<lang>/` | Each SDK's live checks and the Dockerfile that runs them |
| `contract/` | Shared test data every SDK replays; see [contract/README.md](./contract/README.md) |
| `scripts/` | Scripts that resync `contract/` |
| `verify.sh` | Runs every SDK's live checks |

`php/` is mirrored read-only to [`doubledata/doublecrawl-sdk-php`](https://github.com/doubledata/doublecrawl-sdk-php)
on release; send PHP changes here, not there.

The SDKs behave the same way. A change to one usually belongs in all six, with tests in each.

## Per-language commands

Run these from the language's directory. They are the commands CI runs, so a green run here is a green run
there. A test that reads `contract/` must not be skipped: CI fails on any skipped test.

| SDK | Needs | Setup | Lint | Test |
| --- | --- | --- | --- | --- |
| Node | Node.js 20+ for the tools (the package runs on 18.14+) | `npm ci` | `npm run lint && npm run check:package` | `npm test` |
| Python | [uv](https://docs.astral.sh/uv/) | `uv sync --locked` | `uv run ruff check .`, `uv run ruff format --check .`, `uv run mypy src tests` | `uv run pytest -q -rs` |
| Go | Go 1.23+ | | `gofmt -l .`, `go vet ./...`, `go run honnef.co/go/tools/cmd/staticcheck@latest ./...` | `go test -race -v ./...` |
| PHP | PHP 8.1+, Composer | `composer update --no-interaction --no-progress` | `composer lint` | `vendor/bin/phpunit --fail-on-skipped` |
| Ruby | Ruby 3.0+, Bundler | `bundle install` | part of `bundle exec rake` | `bundle exec rake` |
| Java | JDK 11+ (JDK 21 for the lint and Javadoc) | | `./gradlew spotlessCheck build javadoc` | `./gradlew test` |

The examples are linted too:

```sh
node --check ../examples/node/check.mjs                                  # from node/
uv run ruff check --config pyproject.toml ../examples/python             # from python/
uv run ruff format --check --config pyproject.toml ../examples/python    # from python/
gofmt -l ../examples/go && (cd ../examples/go && go vet ./...)           # from go/
vendor/bin/php-cs-fixer fix --dry-run --diff ../examples/php             # from php/
./gradlew -p ../examples/java spotlessCheck                              # from java/
```

`bundle exec rake` lints `examples/ruby` along with the gem.

## Contract data

Maintainers only. `contract/fixtures.json` and `contract/billing-openapi.json` are vendored: resync them with
the scripts, never edit them by hand. Both need `gh` with read access to the source repository:

```sh
CONTRACT_REPO=<owner/repo> scripts/sync-contract.sh <ref>
BILLING_REPO=<owner/repo> BILLING_SPEC_PATH=<path> scripts/sync-billing.sh <ref>
```

`contract/retry-advice.json` and `contract/billing/*.json` are edited by hand.

## Live verification

Maintainers only. You don't need to run it for a pull request: the test suites cover every change, and a
maintainer runs **Verify** before a release.

The test suites never touch the network. `verify.sh` builds each SDK's example image and runs its live checks
against the production API, so it needs Docker and both keys:

```sh
DOUBLECRAWL_API_KEY=... DOUBLECRAWL_BILLING_KEY=... ./verify.sh
```

Name languages to check only those (`./verify.sh python`). It spends real credits. It also checks that each
package's `LICENSE` matches the root one. The **Verify** workflow in GitHub Actions runs the same checks; its
`live` environment holds the two keys and is restricted to `main`.

## Commits and releases

Write commit messages as [Conventional Commits](https://www.conventionalcommits.org/), scoped to the language
you changed:

```text
fix(python): port and finite timeout checks
fix(ruby): binary input and key whitespace
docs(node): billing interface docs
```

[release-please](https://github.com/googleapis/release-please) reads them to keep one release pull request per
package: `fix` bumps the patch version and `feat` the minor version. Before 1.0, a `!` or a `BREAKING CHANGE:`
footer also bumps the minor version. The scope is for readers; release-please releases every package whose
directory the commit changes. Merging a release pull request tags the release and publishes that package. Do
not edit versions or CHANGELOG entries by hand. release-please runs only while the repository variable
`RELEASE_PLEASE` is `on`.
