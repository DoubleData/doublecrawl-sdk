require "test_helper"

# Replays contract/retry-advice.json. The SDK retries less than the advice: a GET is sent again exactly when the
# advice is "now" for a reason other than a rotated session, a POST only after a refused connection or the
# service's untried-room mark.
class RetryAdviceTest < Minitest::Test
  include RouterStub

  NO_NODE = "no router node usable"
  NOT_REPLAYED = {
    NO_NODE => "differs from contract: nothing was written, retried at once",
    "the caller aborted" => "cannot be expressed: fetch takes no abort signal",
    "a refusal on the pin, session continued" => "differs from client: a target's answer is returned as a page, never retried",
    "a relayed 429 on the pin, session continued" => "differs from client: a target's answer is returned as a page, never retried",
    "a confined request error, relayed as a refusal on the pin" => "differs from client: a target's answer is returned as a page, never retried",
    "a refusal on the pin with a time: now carries none" => "differs from client: a target's answer is returned as a page, never retried"
  }.freeze
  TRANSPORT = {"connect" => Errno::ECONNREFUSED, "reset" => Errno::ECONNRESET, "timeout" => Net::ReadTimeout}.freeze
  DELIVERED = {status: 200, headers: TARGET, body: "ok"}.freeze

  def test_sdk_retries_match_the_advice
    rows = contract("retry-advice.json")["rows"]
    assert_empty NOT_REPLAYED.keys - rows.map { |row| row["name"] }
    mismatches = rows.reject { |row| NOT_REPLAYED.key?(row["name"]) }.flat_map do |row|
      advice = row["advice"] || {} # null: not double-crawl's answer, so no advice
      not_reached = row.dig("input", "transport", "kind") == "connect"
      {
        "GET" => (advice["when"] == "now" && advice["why"] != "session_rotated") || not_reached,
        "POST" => not_reached || advice["why"] == "untried_room"
      }.filter_map do |method, expected|
        "#{row["name"]} (#{method}): expected retried=#{expected}" if retried?(failure(row["input"]), method) != expected
      end
    end
    assert_empty mismatches
  end

  # The allowlisted row is still advised "later"; the SDK sends it again at once.
  def test_no_router_node_row_retried
    row = contract("retry-advice.json")["rows"].find { |r| r["name"] == NO_NODE }
    assert_equal({"transport" => {"kind" => "unavailable"}}, row["input"])
    assert_equal({"when" => "later", "why" => "unavailable"}, row["advice"])
    %w[GET POST].each { |method| assert retried?(failure(row["input"]), method), method }
  end

  private

  # @return [Class, Hash] what the stubbed router does: raise a transport failure or give an answer
  def failure(input)
    if (transport = input["transport"])
      return unavailable if transport["kind"] == "unavailable"
      return TRANSPORT.fetch(transport["kind"]) unless transport["kind"] == "not-api"

      {status: transport["status"], headers: {}, body: "proxy"}
    elsif (service = input["service"])
      pairs = [["X-DD-Answered-By", "double-router"]] + service.fetch("headers", [])
      pairs << ["X-DD-Session-State", service["sessionState"]] if service["sessionState"]
      pairs << ["X-DD-Api-Outcome", service["apiOutcome"]] if service["apiOutcome"]
      {status: service["status"], headers: grouped(pairs), body: JSON.generate(code: service["code"])}
    else
      {status: input["target"]["status"], headers: grouped(input["target"]["headers"]), body: ""}
    end
  end

  def grouped(pairs)
    pairs.group_by(&:first).transform_values { |same| same.map(&:last) }
  end

  # The one node refuses; with only the 90 s floor left the call does not queue.
  def unavailable
    route = DoubleCrawl::Route.new("api.test", ["192.0.2.1"], ->(_ip) {})
    route.deliver(DoubleCrawl::Route::Call.new(nil, Process.clock_gettime(Process::CLOCK_MONOTONIC) + 90, true, nil)) do
      raise Errno::ECONNREFUSED
    rescue => e
      refused = DoubleCrawl::APIConnectionError.new("could not reach DoubleCrawl: #{e.message}")
      refused.failure = :connect
      raise refused
    end
    flunk "expected APIUnavailableError"
  rescue DoubleCrawl::APIUnavailableError => e
    e
  end

  def retried?(failure, method)
    # The client's queue waits seconds before it ends unavailable; the rule it then applies is asked directly.
    return client.send(:retry_connection?, failure, %w[GET HEAD].include?(method)) if failure.is_a?(DoubleCrawl::APIUnavailableError)

    stub_answers(:post, ROUTER, failure, DELIVERED)
    begin
      FakeClock.new.attach(client(timeout: 400)).fetch("https://example.com/", method: method)
    rescue DoubleCrawl::Error
      nil
    end
    @requests.size == 2
  end
end
