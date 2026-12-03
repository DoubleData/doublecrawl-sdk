require "test_helper"

class BillingTest < Minitest::Test
  include RouterStub

  BILLING = "https://app.doublecrawl.com/api/v1"
  BILLING_KEY = "dcb_test_key_0123456789"

  def billing(**options)
    DoubleCrawl::Client.new(billing_key: BILLING_KEY, **options).billing
  end

  def stub_billing(path, *answers)
    stub_answers(:get, %r{\A#{Regexp.escape(BILLING)}/#{path}(\?.*)?\z}, *answers)
  end

  def sent_query
    URI.decode_www_form(@sent.uri.query.to_s).to_h
  end

  def test_billing_balance
    stub_billing("balance", fixture("balance"))
    balance = billing.balance
    assert_equal 600, balance.total
    first, second = balance.lots
    assert_equal ["139672ad-e90f-4a9c-8db4-af3a4fbc4287", "bonus_2fa", 100, 100],
      [first.id, first.source, first.amount, first.remaining]
    assert_equal Time.utc(2027, 2, 8, 15, 47, 44.669r), first.expires_at
    assert first.expires_at.utc?
    assert_equal Time.utc(2026, 11, 10, 15, 47, 44.669r), first.created_at
    assert_nil second.expires_at
    assert balance.frozen?
    assert balance.lots.frozen?
    assert first.frozen?
    assert_equal "Bearer #{BILLING_KEY}", @sent.headers["Authorization"]
    assert_equal "doublecrawl-sdk-ruby/#{DoubleCrawl::VERSION}", @sent.headers["User-Agent"]
    assert_equal "#{BILLING}/balance", @sent.uri.to_s.sub(":443", "")
  end

  def test_billing_tolerates_unknown_fields
    answer = fixture("balance")
    data = JSON.parse(answer[:body])
    data["currency"] = "credits"
    data["lots"][0]["note"] = "new field"
    stub_billing("balance", answer.merge(body: JSON.generate(data)))
    assert_equal 600, billing.balance.total
  end

  def test_billing_usage
    stub_billing("usage", fixture("usage"))
    usage = billing.usage
    assert_equal [Date.new(2026, 11, 3), Date.new(2026, 12, 3), "key"], [usage.from, usage.to, usage.by]
    key, agent = usage.items
    assert_equal ["261b9833168d2c13", nil, "test", nil, 42, 42],
      [key.key_id, key.agent_id, key.name, key.day, key.requests, key.credits]
    assert_equal [nil, "a7c41e0b92d35f68", "Claude Code", 7, 9],
      [agent.key_id, agent.agent_id, agent.name, agent.requests, agent.credits]
    assert_equal [49, 51], [usage.totals.requests, usage.totals.credits]
  end

  def test_billing_usage_by_day
    stub_billing("usage", fixture("usage-by-day"))
    usage = billing.usage(by_day: true)
    assert_equal "day", usage.by
    assert_equal [Date.new(2026, 11, 30), Date.new(2026, 12, 1)], usage.items.map(&:day)
    assert_equal 9007199254740993, usage.totals.credits
    assert_kind_of Integer, usage.totals.credits
  end

  def test_billing_invoices_pagination
    stub_billing("invoices", fixture("invoices"))
    page = billing.invoices
    assert_equal({}, sent_query)
    assert_equal "in_2NfQxL8", page.next_cursor
    paid, void = page.items
    assert_equal ["in_1QaB2cD3eF4gH5iJ", Time.utc(2026, 11, 15, 10, 2, 11), "DC-0002", "Credits top-up", 4900, "paid",
      "https://pay.example.com/invoices/in_1QaB2cD3eF4gH5iJ.pdf", "https://pay.example.com/invoices/in_1QaB2cD3eF4gH5iJ"],
      [paid.id, paid.date, paid.number, paid.description, paid.amount_cents, paid.status, paid.pdf_url, paid.hosted_url]
    assert_equal [nil, nil, 0, "void", nil, nil],
      [void.number, void.description, void.amount_cents, void.status, void.pdf_url, void.hosted_url]

    stub_billing("invoices", fixture("invoices-page2"))
    second = billing.invoices(cursor: page.next_cursor)
    assert_equal({"cursor" => "in_2NfQxL8"}, sent_query)
    assert_nil second.next_cursor
    assert_equal ["DC-0001"], second.items.map(&:number)
  end

  def test_billing_keys
    stub_billing("keys", fixture("keys"))
    active, revoked = billing.keys
    assert_equal ["261b9833168d2c13", "test", "dev@example.com", "active", Time.utc(2026, 11, 10, 16, 2, 31.118r),
      Time.utc(2026, 12, 1, 9, 14, 5.402r)],
      [active.id, active.name, active.owner, active.status, active.created_at, active.last_used_at]
    assert_equal ["revoked", nil], [revoked.status, revoked.last_used_at]
  end

  def test_billing_agents
    stub_billing("agents", fixture("agents"))
    active, revoked = billing.agents
    assert_equal ["a7c41e0b92d35f68", "Claude Code", "claude-code", "dev@example.com", "active",
      Time.utc(2026, 11, 12, 11, 20), Time.utc(2026, 12, 1, 17, 45, 9.881r)],
      [active.id, active.name, active.client, active.owner, active.status, active.created_at, active.last_used_at]
    assert_equal [nil, "revoked", nil], [revoked.owner, revoked.status, revoked.last_used_at]
  end

  def test_billing_problem_maps_to_errors
    stub_billing("balance", fixture("problem-401"))
    error = assert_raises(DoubleCrawl::AuthenticationError) { billing.balance }
    assert_equal [401, "invalid_billing_key", nil, nil], [error.status, error.code, error.request_id, error.retry_after_ms]
    assert_equal "Invalid Billing API key: Send Authorization: Bearer dcb_… with an active Billing API key. (status 401, code invalid_billing_key)", error.message
    [error.message, error.full_message, billing.inspect].each { |text| refute_includes text, BILLING_KEY }

    stub_billing("balance", fixture("problem-403"))
    error = assert_raises(DoubleCrawl::PermissionDeniedError) { billing.balance }
    assert_equal "insufficient_scope", error.code

    stub_billing("balance", fixture("problem-429"))
    clock = FakeClock.new
    error = assert_raises(DoubleCrawl::RateLimitError) { clock.attach(billing).balance }
    assert_equal ["rate_limited", 1000], [error.code, error.retry_after_ms]
    assert_equal 2, @requests.size
    assert_equal [1], clock.waits

    stub_billing("balance", {status: 503, body: "unavailable"}, fixture("balance"))
    clock = FakeClock.new
    assert_equal 600, clock.attach(billing).balance.total
    assert_equal [1], clock.waits

    stub_billing("balance", {status: 500, body: '{"code":"internal_error","title":"Broken"}'}, fixture("balance"))
    error = assert_raises(DoubleCrawl::ServerError) { billing.balance }
    assert_equal ["internal_error", "Broken (status 500, code internal_error)"], [error.code, error.message]
    assert_equal 1, @requests.size
  end

  def test_billing_malformed_answer_is_connection_error
    stub_billing("balance", {status: 200, body: "not json"})
    assert_raises(DoubleCrawl::APIConnectionError) { billing.balance }
    stub_billing("balance", {status: 200, body: "[]"})
    assert_raises(DoubleCrawl::APIConnectionError) { billing.balance }
  end

  def test_billing_wrong_shapes_are_connection_errors
    {"balance" => '{"total":"1","lots":{"id":"x"}}', "keys" => '{"items":[1]}', "agents" => '{"items":"none"}'}
      .each do |path, body|
        stub_billing(path, {status: 200, body: body})
        assert_raises(DoubleCrawl::APIConnectionError, path) { billing.public_send(path) }
      end
  end

  def test_billing_integers_are_strict
    usage = JSON.parse(fixture("usage")[:body])
    usage["totals"]["requests"] = 1.5
    stub_billing("usage", {status: 200, body: JSON.generate(usage)})
    assert_raises(DoubleCrawl::APIConnectionError) { billing.usage }
    invoices = JSON.parse(fixture("invoices")[:body])
    invoices["items"][0]["amountCents"] = "12.5"
    stub_billing("invoices", {status: 200, body: JSON.generate(invoices)})
    assert_raises(DoubleCrawl::APIConnectionError) { billing.invoices }
  end

  def test_billing_malformed_retry_after_is_absent
    limited = fixture("problem-429")
    limited[:headers] = limited[:headers].merge("retry-after" => ["1.5"])
    stub_billing("balance", limited, fixture("balance"))
    clock = FakeClock.new
    clock.attach(billing).balance
    assert_equal [1], clock.waits
    stub_billing("balance", limited)
    assert_nil assert_raises(DoubleCrawl::RateLimitError) { billing(max_retries: 0).balance }.retry_after_ms

    limited[:headers] = limited[:headers].merge("retry-after" => ["99999999999999999999999"])
    stub_billing("balance", limited, fixture("balance"))
    clock = FakeClock.new
    clock.attach(billing(billing_timeout: 60)).balance
    assert_equal [30], clock.waits
  end

  def test_billing_negative_retry_after_is_absent
    limited = fixture("problem-429")
    limited[:headers] = limited[:headers].merge("retry-after" => ["-5"])
    stub_billing("balance", limited, fixture("balance"))
    clock = FakeClock.new
    clock.attach(billing).balance
    assert_equal [1], clock.waits
    stub_billing("balance", limited)
    assert_nil assert_raises(DoubleCrawl::RateLimitError) { billing(max_retries: 0).balance }.retry_after_ms
  end

  def test_billing_retry_after_honoured
    limited = fixture("problem-429")
    limited[:headers] = limited[:headers].merge("retry-after" => ["0"])
    stub_billing("balance", limited, fixture("balance"))
    started = Process.clock_gettime(Process::CLOCK_MONOTONIC)
    assert_equal 600, billing.balance.total
    assert_operator Process.clock_gettime(Process::CLOCK_MONOTONIC) - started, :<, 0.5
    assert_equal 2, @requests.size

    limited[:headers] = limited[:headers].merge("retry-after" => ["7"])
    stub_billing("balance", limited, fixture("balance"))
    clock = FakeClock.new
    clock.attach(billing).balance
    assert_equal [7], clock.waits
  end

  def test_billing_backoff_without_retry_after
    stub_billing("balance", {status: 503, body: ""}, {status: 503, body: ""}, fixture("balance"))
    clock = FakeClock.new
    clock.attach(billing(max_retries: 2)).balance
    assert_equal [1, 2], clock.waits
  end

  def test_billing_retry_waits_capped_and_bounded_by_deadline
    limited = fixture("problem-429")
    limited[:headers] = limited[:headers].merge("retry-after" => ["100"])
    stub_billing("balance", limited, fixture("balance"))
    clock = FakeClock.new
    clock.attach(billing(billing_timeout: 60)).balance
    assert_equal [30], clock.waits

    limited[:headers] = limited[:headers].merge("retry-after" => ["30"])
    stub_billing("balance", limited, fixture("balance"))
    clock = FakeClock.new
    error = assert_raises(DoubleCrawl::RateLimitError) { clock.attach(billing(billing_timeout: 30)).balance }
    assert_equal 30_000, error.retry_after_ms
    assert_equal 1, @requests.size
  end

  def test_billing_missing_key_configuration_error
    with_billing_env(nil) do
      keyless = DoubleCrawl::Client.new(api_key: KEY)
      assert_raises(DoubleCrawl::ConfigurationError) { keyless.billing.balance }
    end
    stub_billing("balance", fixture("balance"))
    with_billing_env("dcb_from_env") { DoubleCrawl::Client.new.billing.balance }
    assert_equal "Bearer dcb_from_env", @sent.headers["Authorization"]
  end

  def test_usage_query_params
    stub_billing("usage", fixture("usage"))
    billing.usage
    assert_equal({}, sent_query)
    billing.usage(from: Date.new(2026, 11, 1), to: Date.new(2026, 12, 1))
    assert_equal({"from" => "2026-11-01", "to" => "2026-12-01"}, sent_query)
    billing.usage(to: Date.new(2026, 12, 1), by_day: true)
    assert_equal({"to" => "2026-12-01", "by" => "day"}, sent_query)
    billing.usage(by_day: false)
    assert_equal({}, sent_query)
  end

  def test_usage_takes_a_time_by_its_own_day
    stub_billing("usage", fixture("usage"))
    billing.usage(from: Time.utc(2026, 11, 1, 23, 30), to: Time.new(2026, 12, 1, 0, 30, 0, "+02:00"))
    assert_equal({"from" => "2026-11-01", "to" => "2026-12-01"}, sent_query)
  end

  def test_usage_rejects_non_dates
    stub_billing("usage", fixture("usage"))
    assert_raises(DoubleCrawl::ValidationError) { billing.usage(from: "2026-11-01") }
    assert_raises(DoubleCrawl::ValidationError) { billing.usage(to: 20_261_201) }
    assert_empty @requests
  end

  def test_timeout_raises_api_timeout_error
    base_url = local_router("", pause: 5)
    started = Process.clock_gettime(Process::CLOCK_MONOTONIC)
    assert_raises(DoubleCrawl::APITimeoutError) do
      billing(billing_base_url: base_url, billing_timeout: 0.5, timeout: 200).balance
    end
    assert_operator Process.clock_gettime(Process::CLOCK_MONOTONIC) - started, :<, 1.5
  end

  def test_empty_billing_key_is_missing
    stub_billing("balance", fixture("balance"))
    with_billing_env("dcb_from_env") { billing(billing_key: "").balance }
    assert_equal "Bearer dcb_from_env", @sent.headers["Authorization"]
  end

  private

  def with_billing_env(value)
    saved = ENV["DOUBLECRAWL_BILLING_KEY"]
    ENV["DOUBLECRAWL_BILLING_KEY"] = value
    yield
  ensure
    ENV["DOUBLECRAWL_BILLING_KEY"] = saved
  end
end
