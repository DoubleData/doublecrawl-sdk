require "test_helper"

# Replays every case of contract/nodes.json: rendezvous order, /nodes answers, merge and health, with the clock
# injected.
class NodesContractTest < Minitest::Test
  include RouterStub

  def test_constants
    k = data["constants"]
    assert_equal k["steadyRefreshMs"], DoubleCrawl::Nodes::STEADY_REFRESH * 1000
    assert_equal k["urgentRefreshMs"], DoubleCrawl::Nodes::URGENT_REFRESH * 1000
    assert_equal k["absencesBeforeDrop"], DoubleCrawl::Nodes::ABSENCES_BEFORE_DROP
    assert_equal k["backoffMs"], DoubleCrawl::Selector::BACKOFF.map { |seconds| seconds * 1000 }
    assert_equal k["blackHoleWindowMs"], DoubleCrawl::Selector::BLACK_HOLE_WINDOW * 1000
    assert_equal k["queueWaitMs"], DoubleCrawl::Route::QUEUE_WAIT * 1000
    assert_equal k["queueMax"], DoubleCrawl::Route::QUEUE_MAX
    assert_equal k["nodesTimeoutMs"], DoubleCrawl::Route::NODES_TIMEOUT * 1000
    assert_equal k["nodesConnectTimeoutMs"], DoubleCrawl::Route::NODES_CONNECT_TIMEOUT * 1000
    assert_equal k["connectTimeoutMs"], DoubleCrawl::Nodes::CONNECT_TIMEOUT * 1000
    assert_equal k["maxNodes"], DoubleCrawl::Nodes::MAX_NODES
    assert_equal k["floorMarginMs"], (DoubleCrawl::Route::FLOOR_MARGIN * 1000).round
  end

  def test_rendezvous
    cases = data["rendezvous"]
    refute_empty cases
    cases.each do |c|
      assert_equal c["order"], DoubleCrawl::Selector.new(-> { c["ips"] }).order(c["sessionId"]), c["name"]
    end
  end

  def test_answers
    cases = data["answers"]
    refute_empty cases
    cases.each do |c|
      headers = c["headers"].group_by { |name, _| name.downcase }.transform_values { |pairs| pairs.map(&:last) }
      result = c["result"]
      want = result.key?("nodes") ? result["nodes"] : (:not_served if result["notServed"])
      got = DoubleCrawl::Nodes.read_answer(c["status"], headers, c["body"].b)
      want.nil? ? assert_nil(got, c["name"]) : assert_equal(want, got, c["name"])
    end
  end

  def test_merge
    cases = data["merge"]
    refute_empty cases
    cases.each do |c|
      nodes = DoubleCrawl::NodeSet.new(c["start"])
      sets = c["answers"].map do |answer|
        nodes.merge(answer)
        nodes.ips.sort
      end
      assert_equal c["sets"], sets, c["name"]
    end
  end

  def test_health
    cases = data["health"]
    refute_empty cases
    cases.each { |c| replay_health(c) }
  end

  private

  def replay_health(c)
    ips = c["ips"]
    now = 0.0
    selector = DoubleCrawl::Selector.new(-> { ips }, now: -> { now })
    c["events"].each do |e|
      now = e["at"] / 1000.0
      where = "#{c["name"]}: at #{e["at"]} #{e["op"]}"
      case e["op"]
      when "eject" then assert_equal e["returns"], selector.eject(e["ip"], e["reason"].tr("-", "_").to_sym), where
      when "success" then selector.succeeded(e["ip"])
      when "timeout" then assert_equal e["returns"], selector.timed_out(e["ip"]), where
      when "reachable" then assert_equal e["returns"], selector.reachable(e["ip"]), where
      when "prune"
        ips = e["ips"]
        selector.prune
      else
        assert_equal e["usable"], selector.order(nil).sort, where
        expiry = selector.next_expiry
        expected = e["nextExpiry"]
        expected.nil? ? assert_nil(expiry, where) : assert_equal(expected, (expiry * 1000).round, where)
      end
    end
  end

  def data
    @data ||= contract("nodes.json")
  end
end
