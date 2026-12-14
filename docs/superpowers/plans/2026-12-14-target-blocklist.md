# Target blocklist — SDK Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Every SDK raises a dedicated `TargetBlocked` error when the router refuses a fetch with `403 {"code":"target_blocked"}`. The router does this for domains on DoubleCrawl's restricted list (government sites). The error is a subclass of each language's 403 permission-denied error, so existing `catch PermissionDenied` code keeps working. Fetch never retries it, and the request is never billed.

**Architecture:** Each language maps an error answer to a class in one function: `apiKind` (Go), `apiError` (Node), `Answers.apiError` (Java), `api_error` (Python), `APIError.class_for` (Ruby) and `ApiException::create` (PHP). One `status == 403 && code == "target_blocked"` branch goes in front of the plain 403 branch, the same way `402 credits_exhausted` and `502 target_unreached` work today. No retry code changes. Every language's retry predicate retries only connection, 500 and `target_unreached` errors, and a 403 is none of those. One new hand-edited row in `contract/retry-advice.json` (`never`) checks this end to end in all six SDKs. `contract/fixtures.json` is vendored from double-router, so the router's `target_blocked` case arrives by resync once the router PR merges (Task 4). Tasks 1–3 do not depend on that resync.

**Tech Stack:** TypeScript (vitest), Go 1.23 (stdlib), Java 11+ (JUnit 5, Gradle), Python (uv, pytest), Ruby (minitest), PHP 8.1 (PHPUnit). release-please writes the CHANGELOGs from Conventional Commits.

## Decisions

- **All six languages, not only Node/Go/Java.** PHP, Python and Ruby map 403 with the same function shape, and the top-level README says every SDK has "the same error classes". Covering three languages would break that promise. The cost is one branch, one class and one test per language. (Default: include. If the owner wants only Node/Go/Java now, drop the PHP/Python/Ruby steps of Tasks 1–3. Task 3's advice row still passes in all six, because a 403 is already `never`.)
- **Go has no class hierarchy.** It gets `KindTargetBlocked` plus `ErrTargetBlocked`, and `errors.Is(err, ErrPermissionDenied)` also matches it, the same way `ErrConnection` matches `KindTimeout`. `err.Kind == KindPermissionDenied` no longer matches a blocked target. That is a behaviour change for code that compares `Kind` directly, so the commit says so.
- **CHANGELOGs are not edited by hand.** release-please builds them from the `feat(...)` commits (`release-please-config.json`; the concurrency PR #15 touched no CHANGELOG). The commit subjects below are the changelog lines.
- **The SDK release is not on the rollout critical path.** The console CLI matches the code string `target_blocked` itself, and `apps/cli/go.mod` pins `doublecrawl-sdk/go v0.1.0`. Any SDK version raises `PermissionDenied` with `code == "target_blocked"` today. This PR adds the typed class only.

## Global Constraints

- Wire: HTTP `403`, `X-DD-Answered-By: double-router`, JSON body `{"code":"target_blocked","error":"<router message>"}`. The message text is the router's own and the SDKs never match on it. Tests use `target domain is on the restricted list` as a stand-in.
- Class names: Node/Python/Ruby `TargetBlockedError`; Java/PHP `TargetBlockedException`; Go `KindTargetBlocked` / `ErrTargetBlocked` (kind string `"target_blocked"`).
- The new class must be a subclass of the 403 class (`PermissionDeniedError` / `PermissionDeniedException`) and must be exported wherever the 403 class is exported.
- Never retried (advice `never` / `own_4xx`), never billed. No retry code changes.
- Do not hand-edit `contract/fixtures.json` or `contract/SOURCE`. Only `scripts/sync-contract.sh` writes them.
- README row text (same meaning in every language; adapt the name only):
  `403 target_blocked: the domain is on DoubleCrawl's restricted list (government sites); not fetched, not billed. Also a <PermissionDenied class>` | `Don't retry: fetch another site`

## Review Focus

1. **Branch order:** the `target_blocked` branch must come before the plain-403 branch in every mapper. If it comes after, the plain branch catches the 403 first and the new class is never chosen. Task 1's tests pin this per language.
2. **Subclass, not sibling:** `instanceof PermissionDenied…` (or `errors.Is(err, ErrPermissionDenied)` in Go) must stay true for a blocked target. Pinned in every Task 1 test.
3. **Go `isAPI`:** `KindTargetBlocked` must be in `isAPI()`, or `errors.Is(err, ErrAPI)` silently stops matching. Pinned in the Go test.
4. **Exports:** Node `index.ts` and Python `__init__.py` (import plus `__all__`). Ruby and PHP load the class from `errors.rb` and by autoload; Java from the `errors` package.

---

## Parallel execution map

| Wave | Tasks | Depends on |
|---|---|---|
| 1 | T1 (one sub-step per language, all parallel) · T3 advice row | — |
| 2 | T2 READMEs | T1 (names) |
| gated | T4 fixture resync | the double-router `target_blocked` PR merged on its `main` |

Files shared: T1 and T4 both touch the contract-test maps. T1 adds the `target_blocked` entries now, and T4 touches only `contract/fixtures.json` and `contract/SOURCE`.

---

### Task 1: `TargetBlocked` error in every SDK

Each sub-step is TDD: write the test, run it and watch it fail, implement, then run it and watch it pass.

#### 1a Node

**Files:** Modify `node/src/errors.ts`, `node/src/index.ts`, `node/test/contract.test.ts`. Create `node/test/errors.test.ts`.

- [ ] Test `node/test/errors.test.ts`:
  ```ts
  import { describe, expect, it } from 'vitest';
  import { apiError } from '../src/errors.js';
  import { PermissionDeniedError, TargetBlockedError } from '../src/index.js';

  const fields = (code: string) => ({ status: 403, code, requestId: 'r1', retryAfterMs: null });

  describe('403 mapping', () => {
    it('target_blocked is a TargetBlockedError and still a PermissionDeniedError', () => {
      const e = apiError('target domain is on the restricted list', fields('target_blocked'));
      expect(e).toBeInstanceOf(TargetBlockedError);
      expect(e).toBeInstanceOf(PermissionDeniedError);
      expect(e.name).toBe('TargetBlockedError');
    });
    it('any other 403 stays a plain PermissionDeniedError', () => {
      const e = apiError('suspended', fields('requester_suspended'));
      expect(e).toBeInstanceOf(PermissionDeniedError);
      expect(e).not.toBeInstanceOf(TargetBlockedError);
    });
  });
  ```
  (Check `APIErrorFields` in `node/src/errors.ts` and match the `fields` literal to its exact keys before running.)
- [ ] Run `cd node && npx vitest run test/errors.test.ts`. Expected: FAIL (`TargetBlockedError` is not exported).
- [ ] `node/src/errors.ts`: add this after `PermissionDeniedError`:
  ```ts
  /** 403 `target_blocked`: the domain is on DoubleCrawl's restricted list. Never retried, never billed. */
  export class TargetBlockedError extends PermissionDeniedError {
    override name = 'TargetBlockedError';
  }
  ```
  In `apiError`, replace the 403 line:
  ```ts
  if (status === 403) {
    return code === 'target_blocked'
      ? new TargetBlockedError(message, fields)
      : new PermissionDeniedError(message, fields);
  }
  ```
- [ ] `node/src/index.ts`: add `TargetBlockedError,` to the `./errors.js` export list, after `TargetUnreachedError`.
- [ ] `node/test/contract.test.ts` `errorClass`: add this line before the plain-403 line:
  `if (status === 403 && code === 'target_blocked') return sdk.TargetBlockedError;`
- [ ] Run `cd node && npm run lint && npm test`. Expected: PASS.
- [ ] Commit `feat(node): TargetBlockedError for 403 target_blocked`.

#### 1b Go

**Files:** Modify `go/errors.go`, `go/contract_test.go`. Create `go/errors_test.go` (`package doublecrawl`, internal, like `retry_advice_test.go`).

- [ ] Test `go/errors_test.go`:
  ```go
  package doublecrawl

  import (
  	"errors"
  	"testing"
  )

  func TestTargetBlockedKind(t *testing.T) {
  	if k := apiKind(403, "target_blocked"); k != KindTargetBlocked {
  		t.Fatalf("kind %v, want %v", k, KindTargetBlocked)
  	}
  	if k := apiKind(403, "requester_suspended"); k != KindPermissionDenied {
  		t.Fatalf("kind %v, want %v", k, KindPermissionDenied)
  	}
  	e := &Error{Kind: KindTargetBlocked, Status: 403, Code: "target_blocked"}
  	for _, s := range []*Error{ErrTargetBlocked, ErrPermissionDenied, ErrAPI} {
  		if !errors.Is(e, s) {
  			t.Errorf("errors.Is(target_blocked, %v) = false", s.Kind)
  		}
  	}
  	if errors.Is(&Error{Kind: KindPermissionDenied}, ErrTargetBlocked) {
  		t.Error("a plain 403 matches ErrTargetBlocked")
  	}
  }
  ```
- [ ] Run `cd go && go test -run TestTargetBlockedKind ./...`. Expected: FAIL (undefined: `KindTargetBlocked`).
- [ ] `go/errors.go`:
  - In the const block, after `KindPermissionDenied`: `KindTargetBlocked Kind = "target_blocked"`
  - In the var block, after `ErrPermissionDenied`: `ErrTargetBlocked = &Error{Kind: KindTargetBlocked}`
  - In `sentinels`, add `ErrTargetBlocked: true,`
  - Update the sentinel doc comment: "…ErrConnection also matches KindTimeout and KindUnavailable, and ErrPermissionDenied also matches KindTargetBlocked."
  - In `Is`, add this case after `case KindConnection:`:
    ```go
    case KindPermissionDenied:
    	return e.Kind == KindTargetBlocked
    ```
  - In `isAPI`: add `KindTargetBlocked` to the case list.
  - In `apiKind`, before `case status == 403:`:
    ```go
    case status == 403 && code == "target_blocked":
    	return KindTargetBlocked
    ```
- [ ] `go/contract_test.go` `expectedKind`: add `{403, "target_blocked"}: doublecrawl.KindTargetBlocked,` and re-run gofmt to realign.
- [ ] Run `cd go && gofmt -l . && go vet ./... && go test -race ./...`. Expected: no gofmt output, PASS.
- [ ] Commit `feat(go): KindTargetBlocked for 403 target_blocked (errors.Is ErrPermissionDenied still matches; Kind == KindPermissionDenied no longer does)`.

#### 1c Java

**Files:** Create `java/src/main/java/com/doublecrawl/errors/TargetBlockedException.java` and `java/src/test/java/com/doublecrawl/TargetBlockedTest.java`. Modify `java/src/main/java/com/doublecrawl/Answers.java` and `java/src/test/java/com/doublecrawl/ContractReplayTest.java`.

- [ ] Test `TargetBlockedTest.java` (package `com.doublecrawl`, so it can call package-private `Answers.apiError`):
  ```java
  package com.doublecrawl;

  import static org.junit.jupiter.api.Assertions.assertFalse;
  import static org.junit.jupiter.api.Assertions.assertInstanceOf;

  import com.doublecrawl.errors.ApiException;
  import com.doublecrawl.errors.PermissionDeniedException;
  import com.doublecrawl.errors.TargetBlockedException;
  import org.junit.jupiter.api.Test;

  class TargetBlockedTest {
      @Test
      void targetBlockedIsAPermissionDenied() {
          ApiException e = Answers.apiError(403, "target_blocked", "target domain is on the restricted list", "r1", null);
          assertInstanceOf(TargetBlockedException.class, e);
          assertInstanceOf(PermissionDeniedException.class, e);
      }

      @Test
      void otherForbiddenStaysPlain() {
          ApiException e = Answers.apiError(403, "requester_suspended", "suspended", "r1", null);
          assertInstanceOf(PermissionDeniedException.class, e);
          assertFalse(e instanceof TargetBlockedException);
      }
  }
  ```
- [ ] Run `cd java && ./gradlew test --tests com.doublecrawl.TargetBlockedTest`. Expected: FAIL (does not compile).
- [ ] `TargetBlockedException.java`:
  ```java
  package com.doublecrawl.errors;

  /**
   * The target's domain is on DoubleCrawl's restricted list (403 {@code target_blocked}). Not fetched,
   * not billed, never retried.
   */
  public class TargetBlockedException extends PermissionDeniedException {
      private static final long serialVersionUID = 1L;

      /**
       * Creates the exception.
       *
       * @param status HTTP status of the answer
       * @param code machine-readable error code
       * @param message human-readable description
       * @param requestId request id of the failed call, or {@code null}
       * @param retryAfterMs advised wait before trying again, or {@code null}
       */
      public TargetBlockedException(
              int status, String code, String message, String requestId, Long retryAfterMs) {
          super(status, code, message, requestId, retryAfterMs);
      }
  }
  ```
- [ ] `Answers.apiError`, `case 403:`:
  ```java
  case 403:
      if ("target_blocked".equals(code)) {
          return new TargetBlockedException(status, code, message, requestId, retryAfterMs);
      }
      return new PermissionDeniedException(status, code, message, requestId, retryAfterMs);
  ```
  Add `import com.doublecrawl.errors.TargetBlockedException;`.
- [ ] `ContractReplayTest.errorClass`, `case 403:`: `return "target_blocked".equals(code) ? TargetBlockedException.class : PermissionDeniedException.class;` (plus the import).
- [ ] Run `cd java && ./gradlew spotlessApply && ./gradlew spotlessCheck build javadoc test`. Expected: PASS.
- [ ] Commit `feat(java): TargetBlockedException for 403 target_blocked`.

#### 1d Python

**Files:** Modify `python/src/doublecrawl/_errors.py`, `python/src/doublecrawl/__init__.py`, `python/tests/test_contract.py`. Create `python/tests/test_errors.py`.

- [ ] Test `python/tests/test_errors.py`:
  ```python
  from doublecrawl import PermissionDeniedError, TargetBlockedError
  from doublecrawl._errors import api_error


  def test_target_blocked_is_a_permission_denied() -> None:
      e = api_error(403, "target_blocked", "target domain is on the restricted list", "r1", None)
      assert type(e) is TargetBlockedError
      assert isinstance(e, PermissionDeniedError)


  def test_other_403_stays_plain() -> None:
      assert type(api_error(403, "requester_suspended", "suspended", "r1", None)) is PermissionDeniedError
  ```
- [ ] Run `cd python && uv run pytest -q tests/test_errors.py`. Expected: FAIL (ImportError).
- [ ] `_errors.py`: add this after `PermissionDeniedError`:
  ```python
  class TargetBlockedError(PermissionDeniedError):
      """The target's domain is on DoubleCrawl's restricted list (403 `target_blocked`). Not fetched,
      not billed, never retried."""
  ```
  In `api_error`, before `elif status == 403:`:
  ```python
  elif status == 403 and code == "target_blocked":
      cls = TargetBlockedError
  ```
- [ ] `__init__.py`: add `TargetBlockedError,` to the import from `._errors` and `"TargetBlockedError",` to `__all__` (alphabetical, before `TargetUnreachedError`).
- [ ] `tests/test_contract.py` `ERRORS`: add `(403, "target_blocked"): doublecrawl.TargetBlockedError,`.
- [ ] Run `cd python && uv run ruff check . && uv run ruff format --check . && uv run mypy src tests && uv run pytest -q -rs`. Expected: PASS.
- [ ] Commit `feat(python): TargetBlockedError for 403 target_blocked`.

#### 1e Ruby

**Files:** Modify `ruby/lib/doublecrawl/errors.rb` and `ruby/test/contract_test.rb`. Create `ruby/test/errors_test.rb`.

- [ ] Test `ruby/test/errors_test.rb`:
  ```ruby
  require "test_helper"

  class ErrorsTest < Minitest::Test
    def test_target_blocked_is_a_permission_denied
      cls = DoubleCrawl::APIError.class_for(403, "target_blocked")
      assert_equal DoubleCrawl::TargetBlockedError, cls
      assert_operator cls, :<, DoubleCrawl::PermissionDeniedError
    end

    def test_other_403_stays_plain
      assert_equal DoubleCrawl::PermissionDeniedError, DoubleCrawl::APIError.class_for(403, "requester_suspended")
    end
  end
  ```
- [ ] Run `cd ruby && bundle exec ruby -Ilib -Itest test/errors_test.rb`. Expected: FAIL (NameError).
- [ ] `errors.rb`: in `class_for`, change `when 403 then PermissionDeniedError` to
  `when 403 then (code == "target_blocked") ? TargetBlockedError : PermissionDeniedError`.
  After `class PermissionDeniedError < APIError; end`, add:
  ```ruby
  # The target's domain is on DoubleCrawl's restricted list (403 +target_blocked+). Not fetched,
  # not billed, never retried.
  class TargetBlockedError < PermissionDeniedError; end
  ```
- [ ] `test/contract_test.rb`: add `[403, "target_blocked"] => DoubleCrawl::TargetBlockedError,`.
- [ ] Run `cd ruby && bundle exec rake`. Expected: tests and standard PASS.
- [ ] Commit `feat(ruby): TargetBlockedError for 403 target_blocked`.

#### 1f PHP

**Files:** Create `php/src/Exception/TargetBlockedException.php` and `php/tests/ErrorsTest.php`. Modify `php/src/Exception/ApiException.php` and `php/tests/ContractTest.php`.

- [ ] Test `php/tests/ErrorsTest.php`:
  ```php
  <?php

  declare(strict_types=1);

  namespace DoubleCrawl\Tests;

  use DoubleCrawl\Exception\ApiException;
  use DoubleCrawl\Exception\PermissionDeniedException;
  use DoubleCrawl\Exception\TargetBlockedException;
  use PHPUnit\Framework\TestCase;

  final class ErrorsTest extends TestCase
  {
      public function testTargetBlockedIsAPermissionDenied(): void
      {
          $e = ApiException::create('target domain is on the restricted list', 403, 'target_blocked', 'r1', null);
          self::assertInstanceOf(TargetBlockedException::class, $e);
          self::assertInstanceOf(PermissionDeniedException::class, $e);
      }

      public function testOther403StaysPlain(): void
      {
          $e = ApiException::create('suspended', 403, 'requester_suspended', 'r1', null);
          self::assertSame(PermissionDeniedException::class, $e::class);
      }
  }
  ```
- [ ] Run `cd php && vendor/bin/phpunit --filter ErrorsTest`. Expected: FAIL (class not found).
- [ ] `TargetBlockedException.php`:
  ```php
  <?php

  declare(strict_types=1);

  namespace DoubleCrawl\Exception;

  /** The target's domain is on DoubleCrawl's restricted list (403 `target_blocked`). Not fetched, not billed, never retried. */
  class TargetBlockedException extends PermissionDeniedException {}
  ```
- [ ] `ApiException::create` `match`: add `$status === 403 && $errorCode === 'target_blocked' => TargetBlockedException::class,` before `$status === 403 => …`.
- [ ] `tests/ContractTest.php`: add `'403 target_blocked' => TargetBlockedException::class,` and its `use`.
- [ ] Run `cd php && composer lint && vendor/bin/phpunit --fail-on-skipped`. Expected: PASS.
- [ ] Commit `feat(php): TargetBlockedException for 403 target_blocked`.

---

### Task 2: READMEs

**Files:** Modify `node/README.md`, `go/README.md`, `java/README.md`, `python/README.md`, `ruby/README.md`, `php/README.md` and `README.md`.

- [ ] In each language's error table, add a row directly after the PermissionDenied row:
  - Node/Python/Ruby: `| \`TargetBlockedError\` | 403 \`target_blocked\`: the domain is on DoubleCrawl's restricted list (government sites); not fetched, not billed. Extends \`PermissionDeniedError\` | Don't retry: fetch another site |`
  - Java/PHP: the same with `TargetBlockedException` / `PermissionDeniedException`.
  - Go: `| \`KindTargetBlocked\` | \`ErrTargetBlocked\` | 403 \`target_blocked\`: the domain is on DoubleCrawl's restricted list (government sites); not fetched, not billed. Also matches \`ErrPermissionDenied\` | Don't retry: fetch another site |`. In the `KindAPI` row, change "from `KindBadRequest` to `KindServer`" to "from `KindBadRequest` to `KindServer`, `KindTargetBlocked` included".
- [ ] Change each PermissionDenied row's meaning from "403: the key may not do this" to "Any other 403: the key may not do this, or the workspace is suspended".
- [ ] Top-level `README.md`, "Errors, retries and timeouts": after the sentence that lists the error classes, add:
  "A `403 target_blocked` means the domain is on DoubleCrawl's restricted list (government sites). It raises the target-blocked error, a subclass of the permission-denied error, and is never retried or billed."
- [ ] Run `cd python && uv run pytest -q tests/test_readme.py`, `cd ruby && bundle exec ruby -Ilib -Itest test/readme_test.rb` and `cd php && vendor/bin/phpunit --filter ReadmeTest`. Expected: PASS (the README samples still run).
- [ ] Commit `docs: 403 target_blocked in the error tables`.

---

### Task 3: Retry advice row (hand-edited, lands now)

**Files:** Modify `contract/retry-advice.json`.

- [ ] Insert this row directly after the `"401 unauthorized"` row (around line 226):
  ```json
  {
    "name": "403 target_blocked: a restricted domain, never",
    "input": {
      "service": {
        "status": 403,
        "code": "target_blocked"
      }
    },
    "advice": {
      "when": "never",
      "why": "own_4xx"
    }
  },
  ```
- [ ] Run every language's retry-advice replay: `cd node && npx vitest run test/retry-advice.test.ts`; `cd go && go test -run Advice ./...`; `cd java && ./gradlew test --tests com.doublecrawl.RetryAdviceTest`; `cd python && uv run pytest -q tests/test_retry_advice.py`; `cd ruby && bundle exec ruby -Ilib -Itest test/retry_advice_test.rb`; `cd php && vendor/bin/phpunit --filter RetryAdviceTest`. Expected: PASS in all six (the row sends one GET, and no SDK retries it). This row is the end-to-end "never retried" check. It passes with or without Task 1, so it guards against a future retry change.
- [ ] Commit `test(contract): 403 target_blocked is never retried`.

---

### Task 4: Resync fixtures from double-router (GATED on the router PR)

Do not start until the double-router `target_blocked` PR has merged on its `main`.

**Files:** `contract/fixtures.json`, `contract/SOURCE` (script output only).

- [ ] Run `CONTRACT_REPO=<router owner/repo> scripts/sync-contract.sh <router main sha>`.
- [ ] Check that `fixtures.json` now has a `POST /request` case whose response is status `403`, has header `X-DD-Answered-By: double-router`, and has a body that decodes to `{"code":"target_blocked","error":"<router message>"}`:
  `python3 -c "import json,base64;c=json.load(open('contract/fixtures.json'))['cases'];print([x['name'] for x in c if x['response']['status']==403 and b'target_blocked' in base64.b64decode(x['response']['bodyBase64'])])"`. Expected: one or more names.
  If there are none, the router PR shipped no fixture case. Ask for one there. Never add it here by hand.
- [ ] Run every language's full test command (CONTRIBUTING.md table). Expected: PASS. The contract maps already know `403 target_blocked` from Task 1. Go's `expectedKind` fails on any unmapped pair, so a different code from the router shows up here.
- [ ] Commit `test(contract): resync fixtures from double-router <sha> (403 target_blocked)`.

---

## Rollout

- Tasks 1–3 can merge independently of the router and console. A `TargetBlocked` class that never fires is harmless.
- Task 4 follows the router merge. The SDK release (release-please PRs per language) can come any time after. The console CLI does not need it (it switches on the code string, and `apps/cli/go.mod` pins `doublecrawl-sdk/go v0.1.0`).
- Push, PR and the post-push `gh pr view <n> --json state` check happen only when the owner asks.

## Self-review notes

- No retry code changes: `retryFetch` (Go), `retryable` (Node, `node/src/fetch.ts`) and the Java/Python/Ruby/PHP equivalents return false for a 403 of any code. Task 3 proves it per language.
- Billing API 403s go through the same mappers. The Billing API never sends `target_blocked`, so its mapping does not change.
