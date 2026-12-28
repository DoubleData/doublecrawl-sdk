require "test_helper"

class ClientTest < Minitest::Test
  include RouterStub

  def assert_invalid(**options)
    url = options.key?(:url) ? options.delete(:url) : "https://example.com/"
    assert_raises(DoubleCrawl::ValidationError) { client.fetch(url, **options) }
  end

  def test_validation_rejects_url
    ["ftp://example.com/", "example.com/page", "https://", "https://user@:80/", "", nil, "http://exa mple.com/",
      "https:// /", "https://example.com/a b", "https://example.com/?q=a b", "https://example.com/\n",
      "https://example.com/\x01", "https://example.com/\x7f", "https://user@/x", "https://example.com/\xff",
      URI("https://example.com/")].each do |url|
      assert_invalid(url: url)
    end
  end

  def test_validation_rejects_binary_non_ascii_text
    assert_invalid(url: "https://example.com/\xff".b)
    assert_invalid(headers: {"X-Name" => "\xff".b})
    assert_invalid(method: "G\xffT".b)
  end

  def test_validation_rejects_argument_types
    assert_invalid(method: :get)
    assert_invalid(headers: "Accept: */*")
    assert_invalid(headers: {"Accept" => 5})
    assert_invalid(headers: {"Accept" => ["text/html", nil]})
    assert_invalid(body: {a: 1})
    assert_invalid(body: "\xff")
    assert_invalid(session_id: 5)
    assert_invalid(request_id: 5)
    assert_invalid(country: :de)
  end

  def test_url_check_is_lenient
    stub_router
    ["https://example.com/%zz", "https://example.com/50%-off#a%"].each do |url|
      client.fetch(url)
      assert_equal url, sent_json["url"]
    end
    assert_invalid(url: "https://:80/")
  end

  def test_base_urls_with_query_or_fragment_rejected
    ["https://api.example.com/?x=1", "https://api.example.com/#top", "https://api.example.com?"].each do |url|
      assert_raises(DoubleCrawl::ConfigurationError, url) { client(base_url: url) }
      assert_raises(DoubleCrawl::ConfigurationError, url) { client(billing_base_url: url) }
    end
  end

  def test_url_port_checked
    stub_router
    ["https://e.com:/", "https://e.com:1/", "https://e.com:65535/x", "https://[::1]:8080/", "https://u:p@e.com:443/"]
      .each do |url|
        client.fetch(url)
        assert_equal url, sent_json["url"]
      end
    bad = ["https://e.com:abc/", "https://e.com:0/", "https://e.com:70000/", "https://[::1]:99999/",
      "https://e.com:123456/", "https://e.com:1:2/"]
    bad.each do |url|
      assert_invalid(url: url)
      assert_raises(DoubleCrawl::ConfigurationError, url) { client(base_url: url) }
      assert_raises(DoubleCrawl::ConfigurationError, url) { client(billing_base_url: url) }
    end
    client(base_url: "http://127.0.0.1:/", billing_base_url: "https://[::1]:8443/api")
  end

  def test_non_ascii_url_sent_as_given
    stub_router
    client.fetch("https://example.com/żółw", headers: nil)
    assert_equal({"url" => "https://example.com/żółw", "method" => "GET", "headers" => {}}, sent_json)
    client.fetch("HTTPS://bücher.example/")
    assert_equal "HTTPS://bücher.example/", sent_json["url"]
  end

  def test_validation_rejects_header_name
    assert_invalid(headers: {"Bad Header" => "x"})
    assert_invalid(headers: {"Bad:Name" => "x"})
  end

  def test_validation_rejects_session_id
    assert_invalid(session_id: "has spaces")
    assert_invalid(session_id: "a" * 129)
  end

  def test_validation_rejects_request_id
    assert_invalid(request_id: "has spaces")
    assert_invalid(request_id: "")
  end

  def test_validation_rejects_country
    assert_invalid(country: "DEU")
    assert_invalid(country: "1a")
  end

  def test_validation_rejects_redirect
    assert_invalid(redirect: "never")
  end

  def test_validation_rejects_format_and_content
    assert_invalid(format: "pdf")
    assert_invalid(format: "markdown", content: "article")
    assert_invalid(content: "main")
    assert_invalid(format: "raw", content: "main")
  end

  def test_validation_rejects_timeout
    error = assert_invalid(timeout: 10)
    assert_match(/85 s per request/, error.message)
    assert_invalid(timeout: 89.999)
    assert_invalid(timeout: "95")
    assert_invalid(timeout: Float::NAN)
    assert_invalid(timeout: Float::INFINITY)
  end

  def test_client_options_checked_when_built
    [89, 89.999, nil, "95", Float::NAN, Float::INFINITY].each do |timeout|
      error = assert_raises(DoubleCrawl::ConfigurationError) { client(timeout: timeout) }
      assert_match(/85 s per request/, error.message)
    end
    [0, -1, nil, "30", Float::NAN, Float::INFINITY].each do |seconds|
      assert_raises(DoubleCrawl::ConfigurationError) { client(billing_timeout: seconds) }
    end
    [-1, nil, 1.5, "1"].each do |retries|
      assert_raises(DoubleCrawl::ConfigurationError) { client(max_retries: retries) }
    end
    client(timeout: 90, billing_timeout: 0.5, max_retries: 0)
  end

  def test_timeout_of_exactly_90_accepted
    stub_router
    client(timeout: 90).fetch("https://example.com/")
    client.fetch("https://example.com/", timeout: 90)
    assert_equal 2, @requests.size
  end

  def test_keys_with_inner_control_characters_rejected_after_strip
    [" ddr_secret\x01x ", "ddr_secret\tx", "ddr_secret\x7f"].each do |bad|
      [{api_key: bad}, {billing_key: bad}].each do |options|
        error = assert_raises(DoubleCrawl::ConfigurationError) { DoubleCrawl::Client.new(**options) }
        refute_includes error.message, "ddr_secret"
      end
    end
  end

  def test_keys_with_control_characters_rejected
    bad = "ddr_secret\r\nX-Injected: 1"
    [{api_key: bad}, {billing_key: bad}].each do |options|
      error = assert_raises(DoubleCrawl::ConfigurationError) { DoubleCrawl::Client.new(**options) }
      refute_includes error.message, "ddr_secret"
    end
    with_env(bad) do
      error = assert_raises(DoubleCrawl::ConfigurationError) { DoubleCrawl::Client.new }
      assert_includes error.message, "DOUBLECRAWL_API_KEY"
      refute_includes error.message, "ddr_secret"
    end
  end

  def test_keys_stripped_of_surrounding_whitespace
    stub_router
    DoubleCrawl::Client.new(api_key: " ddr_padded\r\n").fetch("https://example.com/")
    assert_equal "Bearer ddr_padded", @sent.headers["Authorization"]
    with_env("ddr_from_env\n") { DoubleCrawl::Client.new(api_key: " \t ").fetch("https://example.com/") }
    assert_equal "Bearer ddr_from_env", @sent.headers["Authorization"]
  end

  def test_empty_api_key_is_missing
    stub_router
    with_env("ddr_from_env") { DoubleCrawl::Client.new(api_key: "").fetch("https://example.com/") }
    assert_equal "Bearer ddr_from_env", @sent.headers["Authorization"]
    with_env(nil) do
      assert_raises(DoubleCrawl::ConfigurationError) { DoubleCrawl::Client.new(api_key: "").fetch("https://example.com/") }
    end
  end

  def test_base_urls_must_be_absolute_http
    [nil, "", "ftp://api.example.com", "api.doublecrawl.com", "https://", "https:///path", "https://:80/",
      "https://user@/x", "https://api.example.com/a b", "https://bücher.example/", "https://example.com/%zz",
      URI("https://api.example.com")].each do |url|
      assert_raises(DoubleCrawl::ConfigurationError) { client(base_url: url) }
      assert_raises(DoubleCrawl::ConfigurationError) { client(billing_base_url: url) }
    end
    client(base_url: "http://127.0.0.1:8080/", billing_base_url: "HTTPS://billing.example/api")
  end

  def test_request_body_shape
    stub_router
    client.fetch("https://example.com/a", method: "post", headers: {"Accept" => "text/html"}, body: "hi",
      country: "DE", redirect: "manual", session_id: "s-1", request_id: "rid-1")
    assert_equal '{"url":"https://example.com/a","method":"POST","headers":{"Accept":["text/html"]},' \
      '"headerOrder":["Accept"],"body":"aGk=","country":"de","redirect":"manual"}', @sent.body
    assert_equal "rid-1", @sent.headers["X-Dd-Request-Id"]
    assert_equal "s-1", @sent.headers["X-Dd-Session-Id"]
    assert_equal "application/json", @sent.headers["Content-Type"]

    client.fetch("https://example.com/b", redirect: "follow")
    assert_equal '{"url":"https://example.com/b","method":"GET","headers":{}}', @sent.body
    assert_match(/\A\h{32}\z/, @sent.headers["X-Dd-Request-Id"])
    refute @sent.headers.key?("X-Dd-Session-Id")
  end

  def test_header_order_sent_as_given
    stub_router
    client.fetch("https://example.com/", headers: {"X-Zeta" => "z", "Cookie" => ["a=1", "b=2"], :Accept => "a"})
    assert_equal ["X-Zeta", "Cookie", "Accept"], sent_json["headerOrder"]
    assert_equal ["a=1", "b=2"], sent_json["headers"]["Cookie"]
  end

  def test_empty_method_is_get
    stub_router
    client.fetch("https://example.com/", method: "")
    assert_equal "GET", sent_json["method"]
  end

  def test_header_order_capped_at_64_names
    stub_router
    names = (1..70).map { |i| "X-H#{i}" }
    client.fetch("https://example.com/", headers: names.to_h { |name| [name, "v"] })
    assert_equal names.first(64), sent_json["headerOrder"]
    assert_equal 70, sent_json["headers"].size
  end

  def test_no_header_order_without_headers
    stub_router
    client.fetch("https://example.com/")
    refute sent_json.key?("headerOrder")
  end

  def test_body_bytes_sent_as_base64
    stub_router
    client.fetch("https://example.com/", method: "POST", body: "\xFF\x00".b)
    assert_equal "/wA=", sent_json["body"]
    client.fetch("https://example.com/", method: "POST", body: "é".encode(Encoding::ISO_8859_1))
    assert_equal ["é"].pack("m0"), sent_json["body"]
  end

  def test_text_replaces_invalid_utf8
    stub_router(body: "caf\xE9".b)
    page = client.fetch("https://example.com/")
    assert_equal "caf�", page.text
    assert_equal "caf\xE9".b, page.body
  end

  def test_binary_body_bytes_exact
    bytes = (0..255).to_a.pack("C*") * 4
    stub_router(body: bytes)
    page = client.fetch("https://example.com/image.png")
    assert_equal bytes, page.body
    assert_equal Encoding::BINARY, page.body.encoding
  end

  def test_multi_value_headers_sent_in_order
    stub_router
    client.fetch("https://example.com/", headers: {"Accept" => ["text/html", "application/json"], "Cookie" => ["a=1", "b=2"]})
    assert_equal({"Accept" => ["text/html", "application/json"], "Cookie" => ["a=1", "b=2"]}, sent_json["headers"])
  end

  def test_no_accept_encoding_by_default
    stub_router
    client.fetch("https://example.com/")
    assert_equal "identity", @sent.headers["Accept-Encoding"]
    assert_equal({}, sent_json["headers"])

    client.fetch("https://example.com/", headers: {"Accept-Encoding" => "gzip"})
    assert_equal({"Accept-Encoding" => ["gzip"]}, sent_json["headers"])
  end

  def test_gzip_decoded_and_headers_cleaned
    gzip = Zlib.gzip("hello gzip")
    stub_router(headers: TARGET.merge("Content-Encoding" => "gzip", "Content-Length" => gzip.bytesize.to_s), body: gzip)
    page = client.fetch("https://example.com/")
    assert_equal "hello gzip", page.text
    assert_nil page.headers["Content-Encoding"]
    assert_nil page.headers["Content-Length"]

    raw = Zlib::Deflate.new(Zlib::DEFAULT_COMPRESSION, -Zlib::MAX_WBITS)
    stub_router(headers: TARGET.merge("Content-Encoding" => "deflate"), body: raw.deflate("hello raw", Zlib::FINISH))
    assert_equal "hello raw", client.fetch("https://example.com/").text

    stub_router(headers: TARGET.merge("Content-Encoding" => "deflate"), body: Zlib::Deflate.deflate("hello zlib"))
    assert_equal "hello zlib", client.fetch("https://example.com/").text
  end

  def test_body_decoding_past_16_mib_kept_as_sent
    gzip = Zlib.gzip("\0" * ((16 << 20) + 1))
    stub_router(headers: TARGET.merge("Content-Encoding" => "gzip"), body: gzip)
    page = client.fetch("https://example.com/")
    assert_equal gzip.b, page.body.b
    assert_equal "gzip", page.headers["Content-Encoding"]
  end

  def test_body_with_bytes_after_its_end_kept_as_sent
    [["deflate", Zlib::Deflate.deflate("a") + "junk"], ["gzip", Zlib.gzip("a") + Zlib.gzip("b")]].each do |encoding, body|
      stub_router(headers: TARGET.merge("Content-Encoding" => encoding), body: body)
      page = client.fetch("https://example.com/")
      assert_equal body.b, page.body.b
      assert_equal encoding, page.headers["Content-Encoding"]
    end
  end

  def test_page_fields
    stub_router(headers: TARGET.merge("Set-Cookie" => ["a=1", "b=2"], "X-DD-Final-Url" => "https://example.com/x",
      "X-DD-Redirects" => "2", "X-DD-Session-Id" => "s-1", "X-DD-Session-State" => "new",
      "X-DD-Retry-After-Ms" => "500", "Retry-After" => "9"), body: '{"a":1}')
    page = client.fetch("https://example.com/")
    assert_equal 200, page.status
    assert_equal ["a=1", "b=2"], page.headers.get_fields("set-cookie")
    assert_equal({"a" => 1}, page.json)
    assert_equal ["delivered", "r1", "https://example.com/x", 2, "s-1", "new", 500],
      [page.outcome, page.request_id, page.final_url, page.redirects, page.session_id, page.session_state, page.retry_after_ms]
  end

  def test_format_and_content_sent
    stub_router(headers: TARGET.merge("X-DD-Format" => "raw", "X-DD-Format-Reason" => "not_html"))
    page = client.fetch("https://example.com/", format: "markdown", content: "main")
    assert_equal "markdown", sent_json["format"]
    assert_equal "main", sent_json["content"]
    assert_equal ["raw", "not_html"], [page.format, page.format_reason]

    stub_router
    page = client.fetch("https://example.com/")
    refute sent_json.key?("format")
    refute sent_json.key?("content")
    assert_equal [nil, nil], [page.format, page.format_reason]
  end

  def test_page_is_read_only
    stub_router(headers: TARGET.merge("Set-Cookie" => ["a=1", "b=2"]), body: "hello")
    page = client.fetch("https://example.com/")
    assert page.body.frozen?
    refute_respond_to page.headers, :[]=
    refute_respond_to page.headers, :delete
    assert page.headers.key?("SET-COOKIE")
    assert_includes page.headers.to_a, ["set-cookie", ["a=1", "b=2"]]
    assert_equal page.headers.to_a.to_h, page.headers.to_h
    assert_equal({"set-cookie" => 2}, page.headers.to_h { |name, values| [name, values.size] }.slice("set-cookie"))
    assert_raises(FrozenError) { page.headers.get_fields("set-cookie") << "c=3" }
    assert_equal '#<DoubleCrawl::Page status=200 outcome="delivered" request_id="r1" body=5 bytes>', page.inspect
  end

  def test_raise_for_outcome
    stub_router
    page = client.fetch("https://example.com/")
    assert_same page, page.raise_for_outcome

    {"absent" => DoubleCrawl::AbsentError, "refused" => DoubleCrawl::RefusedError,
     "request_error" => DoubleCrawl::RefusedError, "throttled" => DoubleCrawl::RefusedError}.each do |outcome, error_class|
      stub_router(status: 404, headers: TARGET.merge("X-DD-Target-Outcome" => outcome))
      page = client.fetch("https://example.com/")
      assert_equal outcome, page.outcome
      error = assert_raises(error_class) { page.raise_for_outcome }
      assert_same page, error.page
      assert_includes error.message, outcome
    end

    stub_router(headers: TARGET.except("X-DD-Target-Outcome"))
    error = assert_raises(DoubleCrawl::RefusedError) { client.fetch("https://example.com/").raise_for_outcome }
    assert_equal "target answered 200: no outcome", error.message
  end

  def test_undecodable_gzip_kept_over_real_socket
    base_url = local_router("HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Length: 15\r\n" \
      "X-DD-Answered-By: target\r\nX-DD-Target-Outcome: delivered\r\nConnection: close\r\n\r\nnot gzip at all")
    page = client(base_url: base_url).fetch("https://example.com/")
    assert_equal "not gzip at all".b, page.body
    assert_equal "gzip", page.headers["Content-Encoding"]
  end

  def test_timeout_bounds_whole_call
    drip = ["HTTP/1.1 200 OK\r\nX-DD-Answered-By: target\r\nContent-Length: 20\r\n\r\n"] + ["x"] * 20
    base_url = local_router(*drip, pause: 0.1)
    slow = client(base_url: base_url)
    started = Process.clock_gettime(Process::CLOCK_MONOTONIC)
    slow.define_singleton_method(:deadline) { |_timeout| started + 0.5 }
    assert_raises(DoubleCrawl::APITimeoutError) { slow.fetch("https://example.com/") }
    assert_operator Process.clock_gettime(Process::CLOCK_MONOTONIC) - started, :<, 1.5
  end

  def test_garbled_answer_is_connection_error
    base_url = local_router("nonsense\r\n\r\n")
    assert_raises(DoubleCrawl::APIConnectionError) { client(base_url: base_url).fetch("https://example.com/") }
  end

  def test_error_text_has_no_key
    stub_router(status: 401, headers: {"X-DD-Answered-By" => "double-router", "X-DD-Request-Id" => "r9"},
      body: '{"code":"unauthorized","error":"missing or unknown bearer token","requestId":"r9"}')
    error = assert_raises(DoubleCrawl::AuthenticationError) { client.fetch("https://example.com/") }
    assert_equal ["unauthorized", 401, "r9"], [error.code, error.status, error.request_id]
    [error.message, error.to_s, error.inspect, error.full_message, client.inspect].each { |text| refute_includes text, KEY }
  end

  def test_router_error_without_json_body
    stub_router(status: 503, headers: {"X-DD-Answered-By" => "double-router", "Retry-After" => "3"}, body: "oops")
    error = assert_raises(DoubleCrawl::ServerError) { client.fetch("https://example.com/") }
    assert_equal ["unknown", nil, 3000], [error.code, error.request_id, error.retry_after_ms]
  end

  def test_router_error_with_empty_code_is_unknown
    ['{"code":""}', '{"error":"boom"}'].each do |body|
      stub_router(status: 400, headers: {"X-DD-Answered-By" => "double-router"}, body: body)
      error = assert_raises(DoubleCrawl::BadRequestError) { client.fetch("https://example.com/") }
      assert_equal "unknown", error.code, body
    end
  end

  def test_negative_retry_after_is_absent
    router_error = {"X-DD-Answered-By" => "double-router"}
    stub_router(status: 503, headers: router_error.merge("Retry-After" => "-3"), body: "oops")
    error = assert_raises(DoubleCrawl::ServerError) { client.fetch("https://example.com/") }
    assert_nil error.retry_after_ms
    stub_router(status: 503, headers: router_error.merge("X-DD-Retry-After-Ms" => "-1", "Retry-After" => "2"), body: "")
    error = assert_raises(DoubleCrawl::ServerError) { client.fetch("https://example.com/") }
    assert_equal 2000, error.retry_after_ms
    stub_router(headers: TARGET.merge("X-DD-Retry-After-Ms" => "-5"))
    assert_nil client.fetch("https://example.com/").retry_after_ms
  end

  def test_malformed_retry_after_is_absent
    router_error = {"X-DD-Answered-By" => "double-router"}
    ["1.5", "1_000", "1e3", "+5", "abc", ""].each do |value|
      stub_router(status: 503, headers: router_error.merge("Retry-After" => value), body: "")
      assert_nil assert_raises(DoubleCrawl::ServerError) { client.fetch("https://example.com/") }.retry_after_ms, value
      stub_router(headers: TARGET.merge("X-DD-Retry-After-Ms" => value))
      assert_nil client.fetch("https://example.com/").retry_after_ms, value
    end
  end

  def test_fallback_status_mapping
    {429 => DoubleCrawl::RateLimitError, 418 => DoubleCrawl::APIError}.each do |status, error_class|
      stub_router(status: status, headers: {"X-DD-Answered-By" => "double-router"}, body: '{"code":"whatever"}')
      error = assert_raises(error_class) { client(max_retries: 0).fetch("https://example.com/") }
      assert_instance_of error_class, error
      assert_equal [status, "whatever"], [error.status, error.code]
    end
  end

  def test_missing_answered_by_is_connection_error
    stub_router(status: 502, headers: {}, body: "bad gateway")
    error = assert_raises(DoubleCrawl::APIConnectionError) { client(max_retries: 0).fetch("https://example.com/") }
    assert_equal 502, error.status
  end

  def test_missing_api_key_configuration_error
    with_env(nil) do
      keyless = DoubleCrawl::Client.new
      assert_raises(DoubleCrawl::ConfigurationError) { keyless.fetch("https://example.com/") }
    end
  end

  def test_env_api_key_used
    stub_router
    with_env("ddr_from_env") { DoubleCrawl::Client.new.fetch("https://example.com/") }
    assert_equal "Bearer ddr_from_env", @sent.headers["Authorization"]
    client.fetch("https://example.com/")
    assert_equal "Bearer #{KEY}", @sent.headers["Authorization"]
  end

  def test_user_agent
    stub_router
    client.fetch("https://example.com/")
    assert_equal "doublecrawl-sdk-ruby/#{DoubleCrawl::VERSION}", @sent.headers["User-Agent"]
  end

  private

  def with_env(value)
    saved = ENV["DOUBLECRAWL_API_KEY"]
    ENV["DOUBLECRAWL_API_KEY"] = value
    yield
  ensure
    ENV["DOUBLECRAWL_API_KEY"] = saved
  end
end
