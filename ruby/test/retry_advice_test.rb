require "test_helper"

# Replays contract/retry-advice.json. The SDK retries less than the advice: a GET is sent again exactly when the
# advice is "now" for a reason other than a rotated session, a POST only after a refused connection or the
# service's untried-room mark.
class RetryAdviceTest < Minitest::Test
  include RouterStub

  NOT_REPLAYED = {
    "the caller aborted" => "cannot be expressed: fetch takes no abort signal",
    "no router node usable" => "cannot be expressed: the SDK talks to one base URL, not a pool of router nodes",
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
      {
        "GET" => advice["when"] == "now" && advice["why"] != "session_rotated",
        "POST" => row.dig("input", "transport", "kind") == "connect" || advice["why"] == "untried_room"
      }.filter_map do |method, expected|
        "#{row["name"]} (#{method}): expected retried=#{expected}" if retried?(failure(row["input"]), method) != expected
      end
    end
    assert_empty mismatches
  end

  private

  # @return [Class, Hash] what the stubbed router does: raise a transport failure or give an answer
  def failure(input)
    if (transport = input["transport"])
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

  def retried?(failure, method)
    stub_answers(:post, ROUTER, failure, DELIVERED)
    begin
      FakeClock.new.attach(client(timeout: 400)).fetch("https://example.com/", method: method)
    rescue DoubleCrawl::Error
      nil
    end
    @requests.size == 2
  end
end
