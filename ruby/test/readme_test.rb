require "test_helper"

# Runs every Ruby sample in README.md against a fake service, checking the values its "# =>" comments show.
class ReadmeTest < Minitest::Test
  include RouterStub

  SAMPLES = File.read(File.expand_path("../README.md", __dir__)).scan(/^```ruby\n(.*?)^```$/m).flatten
  # `puts ... # => value`: the line the sample prints. A value with "…" is only a sketch.
  SHOWN = /^\s*puts .* # => ([^…\n]+)$/

  def test_readme_has_samples
    assert_equal 10, SAMPLES.size
    assert_equal 4, SAMPLES.sum { |sample| sample.scan(SHOWN).size }
  end

  SAMPLES.each.with_index(1) do |sample, n|
    define_method("test_readme_sample_#{n}_runs") do
      fake_service
      out, = capture_io { Object.new.instance_eval { binding }.eval(sample, "README.md") }
      printed = out.lines.map(&:chomp)
      sample.scan(SHOWN).flatten.each { |shown| assert_includes printed, shown }
    end
  end

  def setup
    @saved = ENV.values_at("DOUBLECRAWL_API_KEY", "DOUBLECRAWL_BILLING_KEY")
    ENV["DOUBLECRAWL_API_KEY"] = KEY
    ENV["DOUBLECRAWL_BILLING_KEY"] = "dcb_test_key_0123456789"
  end

  def teardown
    ENV["DOUBLECRAWL_API_KEY"], ENV["DOUBLECRAWL_BILLING_KEY"] = @saved
    super
  end

  private

  # The service: target pages, an httpbin-style echo, a missing page, sessions that are new the first time
  # their id is seen, and the recorded Billing answers.
  def fake_service
    sessions = []
    stub_request(:post, ROUTER).to_return do |request|
      page(JSON.parse(request.body), request.headers["X-Dd-Session-Id"], sessions)
    end
    stub_request(:get, %r{\Ahttps://app\.doublecrawl\.com/api/v1/}).to_return { |request| billing(request.uri) }
  end

  def page(sent, session, sessions)
    url = sent["url"]
    return target("Not found", status: 404, outcome: "absent") if url.end_with?("/doublecrawl-sdk-missing")
    return target(echo(sent), {"Content-Type" => "application/json"}) if url.start_with?("https://httpbin.org/")
    return target("<title>Example Domain</title>") unless session

    state = sessions.include?(session) ? "continued" : "new"
    sessions << session
    target("<title>Example Domain</title>", {"X-DD-Session-Id" => session, "X-DD-Session-State" => state})
  end

  def echo(sent)
    data = sent.fetch("body", "").unpack1("m0")
    headers = sent["headers"].transform_values { |values| values.join(", ") }
    JSON.generate(method: sent["method"], data: data, headers: headers, json: data.empty? ? nil : JSON.parse(data))
  end

  def target(body, headers = {}, status: 200, outcome: "delivered")
    {status: status, body: body, headers: TARGET.merge("X-DD-Target-Outcome" => outcome).merge(headers)}
  end

  def billing(uri)
    name = uri.path.split("/").last
    query = URI.decode_www_form(uri.query.to_s).to_h
    name = "usage-by-day" if name == "usage" && query["by"] == "day"
    name = "invoices-page2" if name == "invoices" && query.key?("cursor")
    fixture(name)
  end
end
