require "test_helper"

class RetryTest < Minitest::Test
  include RouterStub

  ROUTER_ERROR = {"X-DD-Answered-By" => "double-router", "X-DD-Request-Id" => "r1"}.freeze
  INTERNAL = {status: 500, headers: ROUTER_ERROR, body: '{"code":"internal_error","error":"boom"}'}.freeze
  UNREACHED_LATER = {status: 502, headers: ROUTER_ERROR.merge("Retry-After" => "0"),
                     body: '{"code":"target_unreached","error":"unreached"}'}.freeze
  UNANSWERED = {status: 503, headers: {}, body: "proxy down"}.freeze
  DELIVERED = {status: 200, headers: TARGET, body: "ok"}.freeze

  def setup
    @clock = FakeClock.new
  end

  def fetch(method: "GET", **options)
    @clock.attach(client(**options.slice(:max_retries, :timeout, :base_url)))
      .fetch("https://example.com/", method: method, **options.except(:max_retries, :timeout, :base_url))
  end

  def sent_ids
    @requests.map { |request| request.headers["X-Dd-Request-Id"] }
  end

  def answer(fixture)
    response = fixture["response"]
    {status: response["status"], body: response["bodyBase64"].unpack1("m0"),
     headers: response["headers"].group_by(&:first).transform_values { |pairs| pairs.map(&:last) }}
  end

  def test_retry_internal_error_get_once
    stub_answers(:post, ROUTER, INTERNAL, DELIVERED)
    page = fetch(request_id: "abc")
    assert_equal "ok", page.text
    assert_equal ["abc", "abc.r1"], sent_ids
    assert_equal @requests[0].body, @requests[1].body
    assert_equal 1, @clock.waits.size
    assert_in_delta 1, @clock.waits.first, 0.2
  end

  def test_retry_any_service_500_get
    stub_answers(:post, ROUTER, INTERNAL.merge(body: '{"code":"something_new"}'), DELIVERED)
    assert_equal "ok", fetch.text
    assert_equal 2, @requests.size
  end

  def test_no_retry_under_rotated_session
    rotated = ROUTER_ERROR.merge("X-DD-Session-State" => "rotated")
    unreached_now = {status: 502, headers: rotated.merge("X-DD-Retry-After-Ms" => "0"), body: '{"code":"target_unreached"}'}
    [["GET", INTERNAL.merge(headers: rotated), DoubleCrawl::ServerError],
      ["POST", unreached_now, DoubleCrawl::TargetUnreachedError]].each do |method, failure, error_class|
      stub_answers(:post, ROUTER, failure, DELIVERED)
      assert_raises(error_class) { fetch(method: method, session_id: "s1") }
      assert_equal 1, @requests.size, method
    end
  end

  def test_retry_id_cut_to_128
    stub_answers(:post, ROUTER, *[INTERNAL] * 10, DELIVERED)
    fetch(request_id: "a" * 128, max_retries: 10, timeout: 200)
    assert_equal ["a" * 128, "a" * 125 + ".r1", "a" * 124 + ".r10"], sent_ids.values_at(0, 1, 10)
    assert(sent_ids.all? { |id| id.size == 128 })
  end

  def test_no_retry_internal_error_post
    stub_answers(:post, ROUTER, INTERNAL, DELIVERED)
    assert_raises(DoubleCrawl::ServerError) { fetch(method: "POST") }
    assert_equal 1, @requests.size
  end

  def test_only_get_and_head_retry_resets_and_unanswered_5xx
    [Errno::ECONNRESET, EOFError, UNANSWERED].each do |failure|
      {"POST" => 1, "GET" => 2, "HEAD" => 2, "get" => 2}.each do |method, attempts|
        stub_answers(:post, ROUTER, failure, DELIVERED)
        if attempts == 1
          assert_raises(DoubleCrawl::APIConnectionError) { fetch(method: method) }
        else
          assert_equal "ok", fetch(method: method).text
        end
        assert_equal attempts, @requests.size, "#{failure} #{method}"
      end
    end
  end

  def test_no_retry_on_timeout
    stub_answers(:post, ROUTER, Net::OpenTimeout, DELIVERED)
    assert_raises(DoubleCrawl::APITimeoutError) { fetch }
    assert_equal 1, @requests.size
  end

  def test_retry_get_whose_connect_timed_out
    not_connected = lambda do |*, **|
      raise Net::OpenTimeout
    rescue Net::OpenTimeout
      error = DoubleCrawl::APIConnectionError.new("could not reach DoubleCrawl: not connected within 5 s")
      error.failure = :connect
      raise error
    end
    original = DoubleCrawl::Wire.method(:transmit)
    {"GET" => 2, "POST" => 1}.each do |method, attempts|
      sent = 0
      with_transmit(->(*args, **options) { ((sent += 1) == 1) ? not_connected.call : original.call(*args, **options) }) do
        stub_answers(:post, ROUTER, DELIVERED)
        if attempts == 1
          assert_raises(DoubleCrawl::APIConnectionError) { fetch(method: method, timeout: 200) }
        else
          assert_equal "ok", fetch(method: method, timeout: 200).text
        end
      end
      assert_equal attempts, sent, method
    end
  end

  def test_retry_connection_refused
    closed = TCPServer.new("127.0.0.1", 0)
    port = closed.addr[1]
    closed.close
    error = assert_raises(DoubleCrawl::APIConnectionError) do
      fetch(method: "POST", max_retries: 2, base_url: "http://127.0.0.1:#{port}")
    end
    assert_kind_of Errno::ECONNREFUSED, error.cause
    assert_equal 2, @clock.waits.size
  end

  def test_retry_target_unreached_now
    now = cases.find { |fixture| fixture["name"].start_with?("now: target unreached") }
    stub_answers(:post, ROUTER, answer(now), DELIVERED)
    assert_equal "ok", fetch(method: "POST", request_id: "unreached-now").text
    assert_equal ["unreached-now", "unreached-now.r1"], sent_ids
  end

  def test_bare_retry_after_zero_is_not_now
    %w[POST GET].each do |method|
      stub_answers(:post, ROUTER, UNREACHED_LATER, DELIVERED)
      error = assert_raises(DoubleCrawl::TargetUnreachedError) { fetch(method: method) }
      assert_equal 0, error.retry_after_ms
      assert_equal 1, @requests.size
    end
  end

  def test_no_retry_later_cases
    later = cases.select { |fixture| fixture["name"].start_with?("later:") }
    refute_empty later
    later.each do |fixture|
      stub_answers(:post, ROUTER, answer(fixture), DELIVERED)
      result = begin
        fetch
      rescue DoubleCrawl::APIError => error
        error
      end
      assert_equal 1, @requests.size, fixture["name"]
      assert_equal fixture["expect"]["retryAfterMs"], result.retry_after_ms, fixture["name"]
    end
  end

  def test_no_retry_when_under_floor
    # Seconds the first answer takes, against requests sent with a 95 s timeout. 4.5 s leaves 90.5 s,
    # but not after the pause before a retry.
    {6 => 1, 4.5 => 1, 3.5 => 2}.each do |elapsed, attempts|
      stub_answers(:post, ROUTER, ->(_request) { INTERNAL.tap { @clock.now += elapsed } }, DELIVERED)
      if attempts == 1
        assert_raises(DoubleCrawl::ServerError) { fetch(timeout: 95) }
      else
        fetch(timeout: 95)
      end
      assert_equal attempts, @requests.size, "after #{elapsed} s"
    end
  end

  def test_retries_share_one_deadline
    stub_answers(:post, ROUTER, ->(_request) { INTERNAL.tap { @clock.now += 2 } }, DELIVERED)
    remaining = []
    transmit = DoubleCrawl::Wire.method(:transmit)
    spy = lambda do |uri, request, seconds, **options|
      remaining << seconds
      transmit.call(uri, request, seconds, **options)
    end
    DoubleCrawl::Wire.stub(:transmit, spy) { fetch(timeout: 95) }
    assert_equal 95, remaining[0]
    assert_in_delta 95 - 2 - @clock.waits[0], remaining[1], 1e-9
  end

  private

  def cases
    contract("fixtures.json")["cases"]
  end

  # Replaces Wire.transmit with +impl+ for the block.
  def with_transmit(impl)
    original = DoubleCrawl::Wire.method(:transmit)
    DoubleCrawl::Wire.singleton_class.send(:remove_method, :transmit)
    DoubleCrawl::Wire.define_singleton_method(:transmit, &impl)
    yield
  ensure
    DoubleCrawl::Wire.singleton_class.send(:remove_method, :transmit)
    DoubleCrawl::Wire.define_singleton_method(:transmit, original)
  end
end
