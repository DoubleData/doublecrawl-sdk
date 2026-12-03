# Live checks of the Ruby SDK against the production API. Reads DOUBLECRAWL_API_KEY and
# DOUBLECRAWL_BILLING_KEY; prints "ok <n> <name>" per check and stops at the first failure.

require "doublecrawl"
require "resolv"
require "securerandom"

class CheckFailed < StandardError; end

def check(condition, why)
  raise CheckFailed, why unless condition
end

# Runs the block and returns the error it raises, which must be exactly +error_class+.
def raises(error_class)
  yield
rescue => e
  check(e.instance_of?(error_class), "expected #{error_class}, got #{e.class}: #{e.message}")
  e
else
  raise CheckFailed, "expected #{error_class}, got no error"
end

def delivered(page)
  check(page.outcome == "delivered", "outcome #{page.outcome.inspect}, status #{page.status}")
end

CHECKS = [
  ["fetch example.com", {}, lambda do |client|
    page = client.fetch("https://example.com/")
    delivered(page)
    check(page.status == 200, "status #{page.status}")
    check(page.text.include?("Example Domain"), 'body has no "Example Domain"')
    check(!page.request_id.to_s.empty?, "no request id")
  end],
  ["post to httpbin", {}, lambda do |client|
    page = client.fetch("https://httpbin.org/anything", method: "POST",
      headers: {"X-Sdk-Check" => "yes", "Content-Type" => "text/plain"}, body: "hello sdk")
    delivered(page)
    echo = page.json
    check(echo["method"] == "POST", "method #{echo["method"].inspect}")
    check(echo["data"] == "hello sdk", "data #{echo["data"].inspect}")
    check(echo.dig("headers", "X-Sdk-Check") == "yes", "headers #{echo["headers"].inspect}")
  end],
  ["missing page is absent", {}, lambda do |client|
    page = client.fetch("https://example.com/doublecrawl-sdk-missing")
    check(page.status == 404, "status #{page.status}")
    check(page.outcome == "absent", "outcome #{page.outcome.inspect}")
    raises(DoubleCrawl::AbsentError) { page.raise_for_outcome }
  end],
  ["session is kept", {}, lambda do |client|
    sid = "sdk-verify-ruby-#{SecureRandom.hex(4)}"
    first = client.fetch("https://example.com/", session_id: sid)
    second = client.fetch("https://example.com/", session_id: sid)
    ids = [first.session_id, second.session_id]
    check(ids == [sid, sid], "session ids #{ids.inspect}, expected #{sid}")
    check(first.session_state == "new", "first session state #{first.session_state.inspect}")
    check(second.session_state == "continued", "second session state #{second.session_state.inspect}")
  end],
  ["country is accepted", {}, lambda do |client|
    delivered(client.fetch("https://example.com/", country: "DE"))
  end],
  ["connections: an unreachable API server is passed over", {}, lambda do |_client|
    # 192.0.2.1 is a documentation address that never answers; 100 s leaves room to move on after its 5 s.
    nodes = ["192.0.2.1", *Resolv.getaddresses("api.doublecrawl.com").grep(Resolv::IPv4::Regex)]
    [nil, "sdk-verify-ruby-#{SecureRandom.hex(4)}-nodes"].each do |sid|
      delivered(DoubleCrawl::Client.new(nodes: nodes, timeout: 100).fetch("https://example.com/", session_id: sid))
    end
  end],
  ["connections: by hostname", {nodes: []}, lambda do |client|
    delivered(client.fetch("https://example.com/"))
  end],
  ["local validation", {}, lambda do |client|
    raises(DoubleCrawl::ValidationError) { client.fetch("ftp://example.com/") }
    raises(DoubleCrawl::ValidationError) { client.fetch("https://example.com/", timeout: 10) }
  end],
  ["invalid api key", {api_key: "ddr_invalid"}, lambda do |client|
    error = raises(DoubleCrawl::AuthenticationError) { client.fetch("https://example.com/") }
    check(!error.request_id.to_s.empty?, "no request id")
  end],
  ["billing", {}, lambda do |client|
    balance = client.billing.balance
    check(balance.total >= 0, "total #{balance.total}")
    over = balance.lots.select { |lot| lot.remaining > lot.amount }.map(&:id)
    check(over.empty?, "lots with more remaining than their amount: #{over}")
    client.billing.usage
    by_day = client.billing.usage(by_day: true)
    check(by_day.by == "day", "by #{by_day.by.inspect}")
    client.billing.invoices
    check(!client.billing.keys.empty?, "no keys")
    client.billing.agents
  end],
  ["invalid billing key", {billing_key: "dcb_invalid"}, lambda do |client|
    raises(DoubleCrawl::AuthenticationError) { client.billing.balance }
  end]
].freeze

$stdout.sync = true
CHECKS.each.with_index(1) do |(name, options, run), n|
  run.call(DoubleCrawl::Client.new(**options))
  puts "ok #{n} #{name}"
rescue => e
  puts "FAIL #{n} #{name}: #{e.is_a?(CheckFailed) ? e.message : "#{e.class}: #{e.message}"}"
  exit 1
end
