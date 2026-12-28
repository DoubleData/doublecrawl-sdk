require "test_helper"

class ContractTest < Minitest::Test
  include RouterStub

  FIXTURES = Dir.exist?(CONTRACT) ? JSON.parse(File.read(File.join(CONTRACT, "fixtures.json"))) : {"cases" => []}
  ID = /\A[A-Za-z0-9._-]{1,128}\z/
  ERROR_CLASSES = {
    [400, "invalid_request"] => DoubleCrawl::BadRequestError,
    [400, "target_not_allowed"] => DoubleCrawl::BadRequestError,
    [401, "unauthorized"] => DoubleCrawl::AuthenticationError,
    [402, "credits_exhausted"] => DoubleCrawl::InsufficientCreditsError,
    [402, "cost_limit_exceeded"] => DoubleCrawl::LimitReachedError,
    [402, "key_limit_reached"] => DoubleCrawl::LimitReachedError,
    [403, "requester_suspended"] => DoubleCrawl::PermissionDeniedError,
    [403, "target_blocked"] => DoubleCrawl::TargetBlockedError,
    [404, "not_found"] => DoubleCrawl::BadRequestError,
    [405, "method_not_allowed"] => DoubleCrawl::BadRequestError,
    [408, "request_timeout"] => DoubleCrawl::BadRequestError,
    [413, "payload_too_large"] => DoubleCrawl::BadRequestError,
    [422, "no_route"] => DoubleCrawl::BadRequestError,
    [429, "concurrency_limit_reached"] => DoubleCrawl::RateLimitError,
    [429, "target_rate_limited"] => DoubleCrawl::RateLimitError,
    [500, "internal_error"] => DoubleCrawl::ServerError,
    [502, "target_unreached"] => DoubleCrawl::TargetUnreachedError,
    [502, "invalid_target_answer"] => DoubleCrawl::ServerError,
    [502, "response_too_large"] => DoubleCrawl::ServerError
  }.freeze

  FIXTURES["cases"].each_with_index do |fixture, index|
    next unless fixture["request"]["path"] == "/request" && fixture["request"]["method"] == "POST"

    define_method("test_contract_replay_#{index + 1}_#{fixture["name"].gsub(/\W+/, "_")}") { replay(fixture) }
  end

  def test_contract_fixtures_present
    require_contract
    refute_empty FIXTURES["cases"]
  end

  private

  def replay(fixture)
    request, response, expect = fixture.values_at("request", "response", "expect")
    target = parse_target(request["body"])
    request_id = request["headers"]["X-DD-Request-Id"]
    request_id = nil unless ID.match?(request_id)
    session_id = request["headers"]["X-DD-Session-Id"]
    ids_valid = request_id && (session_id.nil? || ID.match?(session_id))
    session_id = "replay-session" unless session_id.nil? || ID.match?(session_id)

    stub_router(status: response["status"], body: response["bodyBase64"].unpack1("m0"),
      headers: response["headers"].group_by(&:first).transform_values { |pairs| pairs.map(&:last) })
    url, options = target ? [target["url"], {method: target["method"], headers: target["headers"] || {}, format: target["format"], content: target["content"]}] : ["https://example.com/", {}]
    result = begin
      client(max_retries: 0).fetch(url, **options, request_id: request_id, session_id: session_id)
    rescue DoubleCrawl::Error => error
      error
    end

    # A format or content the service rejects is rejected here first, before anything is sent.
    if expect["code"] == "invalid_request" && (target&.key?("format") || target&.key?("content"))
      assert_instance_of DoubleCrawl::ValidationError, result
      assert_empty @requests
      return
    end

    assert_request_side(request, session_id) if target && ids_valid && request["token"]
    if expect["answeredBy"] == "target"
      assert_page(result, response, expect)
    else
      assert_router_error(result, response, expect)
    end
  end

  def parse_target(body)
    target = JSON.parse(body)
    target if target.is_a?(Hash) && !target.key?("expect")
  rescue JSON::ParserError
    nil
  end

  def assert_request_side(request, session_id)
    # The fixtures predate headerOrder: the SDK adds it in the order the headers were given.
    expected = JSON.parse(request["body"])
    expected["headerOrder"] = expected["headers"].keys unless expected["headers"].empty?
    assert_equal expected, sent_json
    assert_equal request["headers"]["X-DD-Request-Id"], @sent.headers["X-Dd-Request-Id"]
    if session_id
      assert_equal session_id, @sent.headers["X-Dd-Session-Id"]
    else
      refute @sent.headers.key?("X-Dd-Session-Id")
    end
    assert_equal "Bearer #{KEY}", @sent.headers["Authorization"]
  end

  def assert_page(page, response, expect)
    assert_instance_of DoubleCrawl::Page, page
    assert_equal expect["targetOutcome"], page.outcome
    assert_equal expect["requestId"], page.request_id
    encoding = response["headers"].find { |name, _| name.casecmp?("Content-Encoding") }&.last
    if %w[br zstd].include?(encoding)
      assert_equal response["bodyBase64"].unpack1("m0"), page.body
      assert_equal encoding, page.headers["Content-Encoding"]
    elsif expect.key?("bodyText")
      assert_equal expect["bodyText"], page.text
    end
    {"sessionId" => :session_id, "sessionState" => :session_state, "finalUrl" => :final_url,
     "redirects" => :redirects, "retryAfterMs" => :retry_after_ms, "format" => :format,
     "formatReason" => :format_reason}.each do |key, reader|
      assert_equal expect[key], page.public_send(reader), reader if expect.key?(key)
    end
  end

  def assert_router_error(error, response, expect)
    assert_instance_of error_class(response["status"], expect["code"]), error
    assert_equal expect["code"], error.code
    # A null requestId marks an id the service generated: the error carries the answer's header.
    request_id = expect["requestId"] || response["headers"].find { |name, _| name.casecmp?("X-DD-Request-Id") }.last
    assert_equal request_id, error.request_id
    assert_equal expect["retryAfterMs"], error.retry_after_ms if expect.key?("retryAfterMs")
  end

  def error_class(status, code)
    ERROR_CLASSES.fetch([status, code])
  end
end
