require "test_helper"
require "openssl"

# Router-node routing: the scenarios of contract/nodes.json against a fake send, then the client over real sockets
# (TLS identity, connect limits, two nodes).
class RouteTest < Minitest::Test
  include RouterStub

  A = "10.0.0.1"
  B = "10.0.0.2"
  C = "10.0.0.3"
  # Seconds of timeout that never run out in a test.
  FAR = 1000

  # Answers a send per node from a script (an error is raised, a value returned), "ok <ip>" when the script runs
  # out; records the nodes it was sent to.
  class Fake
    attr_reader :sent

    def initialize(script = {})
      @script = script
      @sent = []
      @lock = Mutex.new
    end

    def call(ip)
      outcome = @lock.synchronize do
        @sent << ip
        @script.fetch(ip, []).shift
      end
      outcome = outcome.call if outcome.is_a?(Proc)
      raise outcome if outcome.is_a?(Exception)

      outcome || "ok #{ip}"
    end
  end

  def setup
    @t = 0.0
    # Real-socket tests send to hostnames such as api.test through local servers.
    WebMock.disable!
  end

  def teardown
    WebMock.enable!
    super
  end

  # --- the route against a fake send ---

  def test_s1_session_pins_a_node
    route = route([A, B, C])
    fake = Fake.new
    5.times { deliver(route, fake, "s") }
    assert_equal [first_for("s", [A, B, C])] * 5, fake.sent
  end

  def test_no_session_spreads_at_random
    route = route([A, B, C])
    fake = Fake.new
    300.times { deliver(route, fake) }
    assert_equal [A, B, C], fake.sent.uniq.sort
  end

  def test_s2_s4_connect_failure_fails_over
    [Errno::ECONNREFUSED.new, Net::OpenTimeout.new, OpenSSL::SSL::SSLError.new("handshake")].each do |cause|
      route = route([A, B])
      first = first_for("s", [A, B])
      other = ([A, B] - [first]).first
      fake = Fake.new(first => [failure(:connect, cause)])
      assert_equal "ok #{other}", deliver(route, fake, "s")
      assert_equal "ok #{other}", deliver(route, fake, "s"), "#{cause.class}: the first node stays out"
      assert_equal [first, other, other], fake.sent
    end
  end

  def test_s5_reset_goes_to_the_retry_policy
    route = route([A, B])
    first = first_for("s", [A, B])
    reset = failure(:reset, Errno::ECONNRESET.new)
    fake = Fake.new(first => [reset])
    assert_same reset, assert_raises(DoubleCrawl::APIConnectionError) { deliver(route, fake, "s") }
    assert_equal [first], fake.sent
    deliver(route, fake, "s")
    refute_equal first, fake.sent.last, "the reset node is left out"
  end

  def test_s6_read_timeout_and_the_black_hole_window
    route = route([A, B], now: -> { @t })
    first = first_for("s", [A, B])
    other = ([A, B] - [first]).first
    fake = Fake.new(first => [nil, failure(:timeout, Net::ReadTimeout.new), failure(:timeout, Net::ReadTimeout.new)])
    deliver(route, fake, "s")
    @t = 9
    assert_raises(DoubleCrawl::APITimeoutError) { deliver(route, fake, "s") }
    assert_equal [A, B], selector(route).order(nil).sort, "it succeeded 9 s before: not ejected"
    @t = 20
    assert_raises(DoubleCrawl::APITimeoutError) { deliver(route, fake, "s") }
    assert_equal [other], selector(route).order(nil), "no success in the last 10 s: ejected as a black hole"
    deliver(route, fake, "s")
    assert_equal [first, first, first, other], fake.sent
  end

  def test_s7_any_answer_is_a_success
    route = route([A], now: -> { @t })
    fake = Fake.new(A => [failure(:reset, Errno::ECONNRESET.new), "502 from the router"])
    assert_raises(DoubleCrawl::APIConnectionError) { deliver(route, fake) }
    @t = 5
    assert_equal "502 from the router", deliver(route, fake)
    selector(route).eject(A, :connect)
    assert_equal 10, selector(route).next_expiry, "the answer reset the streak: a 5 s backoff again"
  end

  def test_s8_all_failed_waits_until_a_backoff_ends
    with_const(DoubleCrawl::Selector, :BACKOFF, [0.05, 0.1]) do
      route = route([A, B])
      fake = Fake.new(A => [refused], B => [refused])
      started = clock
      assert_match(/\Aok /, deliver(route, fake, "s"))
      assert_includes 0.04..2, clock - started
      assert_equal 3, fake.sent.size
      assert_equal 0, route.waiting
    end
  end

  # A node this call failed that another call's success makes usable again does not send the call round the nodes
  # again at once: each pass waits for a backoff end.
  def test_queue_does_not_spin_on_nodes_this_pass_tried
    with_const(DoubleCrawl::Selector, :BACKOFF, [0.05, 0.1]) do
      route = route([A, B])
      fake = nil
      # Another call's success on the node this pass tried before this one.
      refused_after = lambda do |other|
        lambda do
          selector(route).succeeded(other) if fake.sent.size > 1
          refused
        end
      end
      fake = Fake.new(A => Array.new(3) { refused_after.call(B) }, B => Array.new(3) { refused_after.call(A) })
      started = clock
      assert_match(/\Aok /, deliver(route, fake, "s"))
      assert_equal 7, fake.sent.size
      assert_operator clock - started, :>=, 0.1
    end
  end

  def test_s9_queue_full_fails_at_once
    with_const(DoubleCrawl::Route, :QUEUE_MAX, 1) do
      with_const(DoubleCrawl::Route, :QUEUE_WAIT, 0.5) do
        route = route([A])
        waiter = Thread.new { deliver(route, Fake.new(A => [refused, refused])) }
        Thread.pass until route.waiting == 1
        started = clock
        fake = Fake.new
        error = assert_raises(DoubleCrawl::APIUnavailableError) { deliver(route, fake) }
        assert_operator clock - started, :<, 0.4
        assert_equal "could not connect to api.test: 1 calls already wait for one; retry later", error.message
        assert_nil error.cause, "no node was tried"
        assert_empty fake.sent
        assert_equal "ok #{A}", waiter.value
      end
    end
  end

  def test_s10_wait_runs_out_connect_ejected_tried_again
    with_const(DoubleCrawl::Route, :QUEUE_WAIT, 0.1) do
      route = route([A, B])
      fake = Fake.new(A => [refused], B => [refused])
      started = clock
      assert_match(/\Aok /, deliver(route, fake, "s"))
      assert_operator clock - started, :>=, 0.1
      assert_equal 3, fake.sent.size
    end
  end

  def test_wait_runs_out_none_probeable
    with_const(DoubleCrawl::Route, :QUEUE_WAIT, 0.1) do
      route = route([A])
      fake = Fake.new(A => [failure(:reset, Errno::ECONNRESET.new)])
      assert_raises(DoubleCrawl::APIConnectionError) { deliver(route, fake) }
      error = assert_raises(DoubleCrawl::APIUnavailableError) { deliver(route, fake) }
      assert_match(/none came back/, error.message)
      assert_nil error.cause
      assert_equal [A], fake.sent
    end
  end

  def test_s11_wait_cannot_start
    route = route([A])
    last = refused
    error = assert_raises(DoubleCrawl::APIUnavailableError) do
      deliver(route, Fake.new(A => [last]), deadline: clock + DoubleCrawl::Client::MIN_TIMEOUT + 0.04)
    end
    assert_match(/less than 90 s/, error.message)
    assert_same last, error.cause
  end

  def test_s12_dns_gives_nothing
    lookups = 0
    route = discovering(lookup: ->(_host) { (lookups += 1) && [] })
    fake = Fake.new
    deliver(route, fake)
    assert_equal [nil], fake.sent, "by hostname"
    @t = 4.9
    deliver(route, fake)
    settle(route)
    assert_equal 1, lookups
    @t = 5
    deliver(route, fake)
    settle(route)
    assert_equal 2, lookups, "read again every 5 s while the set is empty"
    assert_equal [nil] * 3, fake.sent
  end

  def test_first_lookup_feeds_the_first_call
    route = discovering(lookup: ->(_host) { [A] })
    fake = Fake.new
    deliver(route, fake)
    assert_equal [A], fake.sent
  end

  def test_first_lookup_waits_at_most_the_connect_timeout
    with_const(DoubleCrawl::Nodes, :CONNECT_TIMEOUT, 0.1) do
      route = discovering(lookup: lambda { |_host|
        sleep 1
        [A]
      })
      fake = Fake.new
      started = clock
      deliver(route, fake)
      assert_operator clock - started, :<, 0.5
      assert_equal [nil], fake.sent
    end
  end

  def test_s13_nodes_not_served
    asked = []
    lookups = 0
    route = discovering(lookup: ->(_host) { (lookups += 1) && [A, B] }, fetch_nodes: ->(ip) { (asked << ip) && :not_served })
    fake = Fake.new
    deliver(route, fake)
    assert_equal [[], 1], [asked, lookups], "the first refresh reads DNS only"
    @t = 30
    deliver(route, fake)
    settle(route)
    assert_equal [[A], 2], [asked, lookups], "not served: DNS stays the source"
    @t = 31
    selector(route).eject(A, :connect)
    @t = 35
    deliver(route, fake)
    settle(route)
    assert_equal [A], asked, "not served: an ejection does not hurry the next refresh"
    @t = 60
    deliver(route, fake)
    settle(route)
    assert_equal [A, A], asked, "every 30 s"
  end

  def test_s14_nodes_becomes_the_source
    answers = [[A, B], [B], [B], [B]]
    lookups = 0
    route = discovering(lookup: ->(_host) { (lookups += 1) && [A] }, fetch_nodes: ->(_ip) { answers.shift })
    fake = Fake.new
    deliver(route, fake)
    [30, 60, 90].each do |at|
      @t = at
      deliver(route, fake)
      settle(route)
      assert_equal [A, B], nodes(route).sort, "at #{at} s"
    end
    @t = 120
    deliver(route, fake)
    settle(route)
    assert_equal [B], nodes(route), "A leaves at its third absence"
    assert_equal 1, lookups, "a list answer ends DNS"
  end

  def test_s15_nodes_answer_ends_a_connect_ejection
    route = nil
    asked = []
    fetch_nodes = lambda do |ip|
      Thread.pass until route.waiting == 1
      asked << ip
      [A]
    end
    route = discovering(lookup: ->(_host) { [A] }, fetch_nodes: fetch_nodes)
    refuse_later = lambda do
      @t = 5
      refused
    end
    fake = Fake.new(A => [refuse_later])
    started = clock
    assert_equal "ok #{A}", deliver(route, fake)
    assert_operator clock - started, :<, 2, "released by the answer, not by the 5 s backoff"
    assert_equal [A], asked
    assert_equal [A, A], fake.sent
  end

  def test_s16_no_failover_under_the_floor
    route = route([A, B])
    first = first_for("s", [A, B])
    last = refused
    fake = Fake.new(first => [last])
    error = assert_raises(DoubleCrawl::APIUnavailableError) { deliver(route, fake, "s", deadline: clock + 89) }
    assert_same last, error.cause
    assert_equal [first], fake.sent, "the first send is exempt; no failover after it"

    previous = refused
    error = assert_raises(DoubleCrawl::APIUnavailableError) do
      deliver(route, fake, "s", deadline: clock + 89, first: false, previous: previous)
    end
    assert_same previous, error.cause
    assert_equal [first], fake.sent, "a later send under the floor sends nothing"
  end

  def test_threads_share_one_route
    with_const(DoubleCrawl::Selector, :BACKOFF, [0.01, 0.02]) do
      with_const(DoubleCrawl::Route, :QUEUE_WAIT, 0.05) do
        with_const(DoubleCrawl::Nodes, :URGENT_REFRESH, 0.01) do
          with_const(DoubleCrawl::Nodes, :STEADY_REFRESH, 0.02) do
            hammer
          end
        end
      end
    end
  end

  # --- the client ---

  def test_routing_applies_to_https_hostnames
    {
      {} => true,
      {base_url: "https://API.example.com/v1"} => true,
      {nodes: []} => false,
      {base_url: "http://api.example.com"} => false,
      {base_url: "https://localhost:8443"} => false,
      {base_url: "https://127.0.0.1"} => false,
      {base_url: "https://[::1]:8443"} => false,
      {base_url: "http://api.example.com", nodes: [A]} => true,
      {base_url: "https://127.0.0.1", nodes: [A]} => true
    }.each do |options, routed|
      assert_equal routed, !client(**options).instance_variable_get(:@route).nil?, options.inspect
    end
  end

  def test_nodes_must_be_ipv4
    [["1.2.3"], ["::1"], ["01.2.3.4"], [" 1.2.3.4"], [1], "1.2.3.4", [nil]].each do |nodes|
      error = assert_raises(DoubleCrawl::ConfigurationError, nodes.inspect) { client(nodes: nodes) }
      assert_match(/nodes/, error.message)
    end
  end

  def test_s17_proxy_goes_by_hostname
    with_proxy("http://127.0.0.1:9") do
      sent = recording_transmit { client(nodes: [A]).fetch("https://example.com/") }
      assert_equal [nil], sent.map { |s| s[:ip] }
    end
  end

  def test_no_proxy_routes
    with_proxy(nil) do
      sent = recording_transmit { client(nodes: [A]).fetch("https://example.com/") }
      assert_equal [A], sent.map { |s| s[:ip] }
      assert_equal DoubleCrawl::Nodes::CONNECT_TIMEOUT, sent[0][:connect_timeout]
    end
  end

  def test_s17_nodes_over_http
    server = server_on(TCPServer.new("127.0.0.1", 0))
    page = client(base_url: "http://api.test:#{server[:port]}/v1", nodes: ["127.0.0.1"]).fetch("https://example.com/")
    assert_equal "ok", page.text
    head = server[:heads].first
    assert_match(%r{\APOST /v1/request HTTP/1.1\r\n}, head)
    assert_match(/^host: api.test:#{server[:port]}\r$/i, head)
  end

  def test_failover_keeps_the_request_id
    first = first_for("s", [A, B])
    sent = recording_transmit(->(ip) { (ip == first) ? failure(:connect, Errno::ECONNREFUSED.new) : nil }) do
      client(nodes: [A, B]).fetch("https://example.com/", session_id: "s", request_id: "same")
    end
    assert_equal [first, ([A, B] - [first]).first], sent.map { |s| s[:ip] }
    assert_equal %w[same same], sent.map { |s| s[:id] }
  end

  def test_s18_a_retry_is_a_new_send
    first = first_for("s", [A, B])
    resets = [failure(:reset, Errno::ECONNRESET.new)]
    sent = recording_transmit(->(_ip) { resets.shift }) do
      FakeClock.new.attach(client(nodes: [A, B])).fetch("https://example.com/", session_id: "s", request_id: "id")
    end
    assert_equal [[first, "id"], [([A, B] - [first]).first, "id.r1"]], sent.map { |s| [s[:ip], s[:id]] }
  end

  def test_nodes_request
    sent = recording_transmit(->(_ip) {}, body: '{"nodes":[{"ip":"10.0.0.7"}]}') do
      assert_equal ["10.0.0.7"], client.send(:ask_nodes, A)
    end
    request = sent[0][:request]
    assert_equal ["GET", "/nodes", "api.doublecrawl.com", "Bearer #{KEY}"],
      [request.method, request.path, request["Host"], request["Authorization"]]
    assert_equal [A, DoubleCrawl::Route::NODES_TIMEOUT, DoubleCrawl::Route::NODES_CONNECT_TIMEOUT],
      sent[0].values_at(:ip, :remaining, :connect_timeout)
  end

  def test_unavailable_is_retried_as_its_last_node_error
    c = client
    {
      nil => [true, true],
      Errno::ECONNREFUSED.new => [true, true],
      Errno::ECONNRESET.new => [false, true],
      Net::OpenTimeout.new => [false, true],
      OpenSSL::SSL::SSLError.new("certificate verify failed") => [false, false]
    }.each do |cause, (post, get)|
      last = cause && failure(:connect, cause)
      unavailable = wrap(DoubleCrawl::APIUnavailableError, last)
      assert_equal [post, get], [false, true].map { |idempotent| c.send(:retry_connection?, unavailable, idempotent) },
        cause.inspect
    end
  end

  # --- real sockets ---

  def test_tls_to_a_node_checks_the_base_host
    {"DNS:api.test" => true, "DNS:other.test" => false, "IP:127.0.0.1" => false}.each do |san, accepted|
      server = server_on(TCPServer.new("127.0.0.1", 0), tls(san))
      routed = client(base_url: "https://api.test:#{server[:port]}", nodes: ["127.0.0.1"], timeout: 90)
      if accepted
        assert_equal "ok", routed.fetch("https://example.com/").text
        assert_equal ["api.test"], server[:snis], "SNI is the base host"
        assert_match(/^host: api.test:#{server[:port]}\r$/i, server[:heads].first)
      else
        error = assert_raises(DoubleCrawl::APIUnavailableError, san) { routed.fetch("https://example.com/") }
        assert_kind_of OpenSSL::SSL::SSLError, error.cause.cause, san
        assert_equal :connect, error.cause.failure
      end
    end
  end

  def test_tls_with_an_ip_base_checks_the_base_ip
    {"IP:10.9.9.9" => true, "IP:127.0.0.1" => false}.each do |san, accepted|
      server = server_on(TCPServer.new("127.0.0.1", 0), tls(san))
      routed = client(base_url: "https://10.9.9.9:#{server[:port]}", nodes: ["127.0.0.1"], timeout: 90)
      if accepted
        assert_equal "ok", routed.fetch("https://example.com/").text
        # Net::HTTP before 0.4 sends an IP base as SNI; later versions send none. Never the node's IP.
        assert_includes [[], ["10.9.9.9"]], server[:snis]
      else
        error = assert_raises(DoubleCrawl::APIUnavailableError, san) { routed.fetch("https://example.com/") }
        assert_kind_of OpenSSL::SSL::SSLError, error.cause.cause, san
      end
    end
  end

  def test_a_rejected_certificate_is_not_retried
    server = server_on(TCPServer.new("127.0.0.1", 0), tls("DNS:other.test"))
    error = assert_raises(DoubleCrawl::APIConnectionError) do
      FakeClock.new.attach(client(base_url: "https://127.0.0.1:#{server[:port]}", max_retries: 3))
        .fetch("https://example.com/")
    end
    assert_kind_of OpenSSL::SSL::SSLError, error.cause
    assert_equal 1, server[:accepts]
  end

  def test_connect_limit_ends_a_hung_handshake_to_a_node
    with_const(DoubleCrawl::Nodes, :CONNECT_TIMEOUT, 0.3) do
      hung = hung_server
      routed = client(base_url: "https://api.test:#{hung[:port]}", nodes: ["127.0.0.1"], timeout: 90)
      started = clock
      error = assert_raises(DoubleCrawl::APIUnavailableError) { routed.fetch("https://example.com/") }
      assert_operator clock - started, :<, 1
      assert_kind_of Net::OpenTimeout, error.cause.cause
      assert Timeout.timeout(2) { hung[:closed].pop }, "the handshake was stopped: the server saw the socket close"
    end
  end

  def test_connect_limit_by_hostname_is_a_connection_error
    with_const(DoubleCrawl::Nodes, :CONNECT_TIMEOUT, 0.3) do
      hung = hung_server
      started = clock
      error = assert_raises(DoubleCrawl::APIConnectionError) do
        client(base_url: "https://127.0.0.1:#{hung[:port]}", max_retries: 0).fetch("https://example.com/")
      end
      assert_operator clock - started, :<, 1
      assert_instance_of DoubleCrawl::APIConnectionError, error
      assert_kind_of Net::OpenTimeout, error.cause
    end
  end

  def test_connect_limit_on_an_unroutable_node
    with_const(DoubleCrawl::Nodes, :CONNECT_TIMEOUT, 0.3) do
      started = clock
      error = assert_raises(DoubleCrawl::APIUnavailableError) do
        client(base_url: "http://api.test", nodes: ["10.255.255.1"], timeout: 90).fetch("https://example.com/")
      end
      assert_operator clock - started, :<, 2
      assert_equal :connect, error.cause.failure
    end
  end

  def test_read_timeout_on_a_node_is_a_timeout
    silent = TCPServer.new("127.0.0.1", 0)
    accepted = Queue.new
    thread = Thread.new { loop { accepted << silent.accept } } # never answers
    (@servers ||= []) << [silent, thread]
    routed = client(base_url: "http://api.test:#{silent.addr[1]}", nodes: ["127.0.0.1"])
    started = clock
    routed.define_singleton_method(:deadline) { |_timeout| started + 0.5 }
    error = assert_raises(DoubleCrawl::APITimeoutError) { routed.fetch("https://example.com/") }
    assert_equal :timeout, error.failure
    assert_equal 1, accepted.size, "not sent to another node"
  end

  def test_two_nodes_with_a_hostname_base
    two_nodes("https://api.test")
  end

  def test_two_nodes_with_an_ip_base
    two_nodes("https://10.9.9.9")
  end

  def test_an_idle_session_older_than_the_limit_is_not_reused
    server = server_on(TCPServer.new("127.0.0.1", 0))
    routed = client(base_url: "http://api.test:#{server[:port]}", nodes: ["127.0.0.1"])
    with_const(DoubleCrawl::Wire::Pool, :IDLE_TIMEOUT, 0.2) do
      2.times { routed.fetch("https://example.com/") }
      sleep 0.3
      routed.fetch("https://example.com/")
    end
    assert_equal [1, 1, 2], server[:connections]
  end

  def test_a_session_no_longer_started_is_never_handed_out
    listener = TCPServer.new("127.0.0.1", 0)
    pool = DoubleCrawl::Wire::Pool.new
    key = ["127.0.0.1", "http", "api.test", listener.addr[1]]
    live, closed = Array.new(2) { Net::HTTP.start("127.0.0.1", listener.addr[1]) }
    pool.checkin(key, live)
    pool.checkin(key, closed)
    closed.finish

    assert_same live, pool.checkout(key)
    assert_nil pool.checkout(key)
  ensure
    [live, closed].each { |http| http.finish if http&.started? }
    listener&.close
  end

  def test_threads_never_share_a_session
    server = server_on(TCPServer.new("127.0.0.1", 0))
    routed = client(base_url: "http://api.test:#{server[:port]}", nodes: ["127.0.0.1"])
    pool = DoubleCrawl::Wire::Pool.new
    in_use = {}
    shared = []
    lock = Mutex.new
    pool.singleton_class.prepend(Module.new do
      define_method(:checkout) do |key|
        super(key).tap do |http|
          next unless http

          lock.synchronize do
            shared << http if in_use[http]
            in_use[http] = true
          end
        end
      end
      define_method(:checkin) do |key, http|
        lock.synchronize { in_use.delete(http) }
        super(key, http)
      end
    end)
    pages = with_const(DoubleCrawl::Wire, :POOL, pool) do
      Array.new(8) { Thread.new { Array.new(10) { routed.fetch("https://example.com/", method: "POST").text } } }
        .flat_map(&:value)
    end
    assert_equal ["ok"] * 80, pages
    assert_empty shared
    assert_operator server[:accepts], :<=, 8, "sessions were reused"
  end

  def test_a_post_that_fails_on_a_reused_session_is_not_sent_again
    server = server_on(TCPServer.new("127.0.0.1", 0), once: true)
    options = {base_url: "http://api.test:#{server[:port]}", nodes: ["127.0.0.1"], max_retries: 3}
    routed = client(**options)
    routed.fetch("https://example.com/", method: "POST")
    error = assert_raises(DoubleCrawl::APIConnectionError) { routed.fetch("https://example.com/", method: "POST") }
    assert_equal :reset, error.failure
    assert_equal [1, 1], server[:connections], "sent once, on the reused connection"
    # The failed session was closed, not pooled: the next call (on a client whose node is not left out) connects anew.
    client(**options).fetch("https://example.com/", method: "POST")
    assert_equal [1, 1, 2], server[:connections]
  end

  private

  def route(ips, **options)
    DoubleCrawl::Route.new("api.test", ips, ->(_ip) {}, **options)
  end

  def discovering(lookup:, fetch_nodes: ->(_ip) {})
    DoubleCrawl::Route.new("api.test", nil, fetch_nodes, lookup: lookup, now: -> { @t })
  end

  def deliver(route, fake, session = nil, deadline: clock + FAR, first: true, previous: nil)
    route.deliver(DoubleCrawl::Route::Call.new(session, deadline, first, previous)) { |ip| fake.call(ip) }
  end

  # Waits for the refresh in flight, if any.
  def settle(route)
    route.instance_variable_get(:@thread)&.join
  end

  def selector(route)
    route.instance_variable_get(:@selector)
  end

  def nodes(route)
    route.instance_variable_get(:@nodes).ips
  end

  def first_for(session, ips)
    DoubleCrawl::Selector.new(-> { ips }).order(session).first
  end

  def clock
    Process.clock_gettime(Process::CLOCK_MONOTONIC)
  end

  # @return [DoubleCrawl::APIConnectionError] as the wire raises it: +kind+ of failure, +cause+ the socket error
  def failure(kind, cause)
    wrap((kind == :timeout) ? DoubleCrawl::APITimeoutError : DoubleCrawl::APIConnectionError, cause)
      .tap { |error| error.failure = kind }
  end

  def refused
    failure(:connect, Errno::ECONNREFUSED.new)
  end

  def wrap(error_class, cause)
    raise error_class, "failed", cause: cause
  rescue error_class => e
    e
  end

  def with_const(owner, name, value)
    old = owner.const_get(name)
    owner.send(:remove_const, name)
    owner.const_set(name, value)
    yield
  ensure
    owner.send(:remove_const, name)
    owner.const_set(name, old)
  end

  def with_proxy(proxy)
    saved = ENV.values_at("http_proxy", "HTTP_PROXY", "no_proxy", "NO_PROXY")
    %w[http_proxy HTTP_PROXY no_proxy NO_PROXY].each { |name| ENV.delete(name) }
    ENV["http_proxy"] = proxy
    yield
  ensure
    %w[http_proxy HTTP_PROXY no_proxy NO_PROXY].zip(saved).each { |name, value| ENV[name] = value }
  end

  # Replaces Wire.transmit for the block: +fail+ gives an error to raise per node IP, or nil to answer +body+.
  # @return [Array<Hash>] what each send carried
  def recording_transmit(fail = ->(_ip) {}, body: "ok")
    sent = []
    transmit = lambda do |_uri, request, remaining, ip: nil, connect_timeout: nil|
      sent << {ip: ip, id: request["X-DD-Request-Id"], request: request, remaining: remaining, connect_timeout: connect_timeout}
      error = fail.call(ip)
      raise error if error

      response = Net::HTTPOK.new("1.1", "200", "OK")
      response["X-DD-Answered-By"] = "target"
      response.instance_variable_set(:@body, body)
      response.instance_variable_set(:@read, true)
      response
    end
    DoubleCrawl::Wire.stub(:transmit, transmit) { yield }
    sent
  end

  def hammer
    asked = 0
    in_flight = 0
    most = 0
    lock = Mutex.new
    fetch_nodes = lambda do |_ip|
      lock.synchronize { most = [most, in_flight += 1].max }
      sleep 0.005
      lock.synchronize do
        in_flight -= 1
        asked += 1
      end
      [A, B, C]
    end
    route = DoubleCrawl::Route.new("api.test", nil, fetch_nodes, lookup: ->(_host) { [A, B] })
    causes = {connect: Errno::ECONNREFUSED, reset: Errno::ECONNRESET, timeout: Net::ReadTimeout}
    unexpected = []
    threads = Array.new(8) do |n|
      Thread.new do
        random = Random.new(n)
        200.times do
          call = DoubleCrawl::Route::Call.new([nil, "s#{n}"].sample(random: random), clock + FAR, true, nil)
          route.deliver(call) do |ip|
            kind = [:ok, :ok, :ok, :connect, :reset, :timeout].sample(random: random)
            (kind == :ok) ? "ok #{ip}" : raise(failure(kind, causes[kind].new))
          end
        rescue DoubleCrawl::APIConnectionError
          nil
        rescue => e
          unexpected << e
        end
      end
    end
    threads.each(&:join)
    settle(route)
    assert_empty unexpected
    assert_equal 0, route.waiting
    assert_operator asked, :>, 0, "refreshes ran"
    assert_equal 1, most, "one refresh at a time"
  end

  # Sends one call to each of two nodes on the loopback and checks which address each connection reached.
  def two_nodes(base)
    probe = begin
      TCPServer.new("127.0.0.2", 0)
    rescue Errno::EADDRNOTAVAIL
      skip "127.0.0.2 is not a loopback address here (Linux has the whole 127/8)"
    end
    probe.close
    server = server_on(TCPServer.new("0.0.0.0", 0), tls("DNS:api.test,IP:10.9.9.9"))
    nodes = ["127.0.0.1", "127.0.0.2"]
    routed = client(base_url: "#{base}:#{server[:port]}", nodes: nodes)
    sessions = nodes.map { |ip| (0..).lazy.map { |n| "s#{n}" }.find { |s| first_for(s, nodes) == ip } }
    calls = sessions + sessions.reverse
    calls.each { |session| routed.fetch("https://example.com/", method: "POST", session_id: session) }
    assert_equal calls.map { |session| first_for(session, nodes) }, server[:locals]
    # Calls go to node A, B, B, A: the second call to each node reuses that node's connection.
    first, second = server[:connections]
    assert_equal [first, second, second, first], server[:connections]
    refute_equal first, second
    assert_equal 2, server[:accepts]
  end

  # A server that accepts connections and never speaks.
  # @return [Hash] its +:port+, and +:closed+, a queue that gets true when a client closed its socket
  def hung_server
    server = TCPServer.new("127.0.0.1", 0)
    closed = Queue.new
    thread = Thread.new do
      loop do
        socket = server.accept
        Thread.new do
          socket.read
          closed << true
        rescue IOError, SystemCallError
          closed << true
        end
      end
    end
    (@servers ||= []) << [server, thread]
    {port: server.addr[1], closed: closed}
  end

  # Serves "ok" from the target to every request on connections it keeps alive, over TLS with +context+ if given;
  # with +once+, answers only the first request on a connection and closes it after reading the second. Records
  # the connections it accepted, each request head, the local address and the connection number it came on, and,
  # over TLS, the SNI.
  def server_on(tcp, context = nil, once: false)
    record = {port: tcp.addr[1], accepts: 0, heads: [], locals: [], connections: [], snis: []}
    context&.servername_cb = lambda do |(_socket, name)|
      record[:snis] << name
      nil
    end
    thread = Thread.new do
      loop do
        raw = tcp.accept
        number = record[:accepts] += 1
        @servers << [raw, Thread.new { serve(raw, context, record, number, once) }]
      end
    end
    (@servers ||= []) << [tcp, thread]
    record
  end

  def serve(raw, context, record, number, once)
    socket = raw
    if context
      socket = OpenSSL::SSL::SSLSocket.new(raw, context)
      socket.sync_close = true
      socket.accept
    end
    served = 0
    loop do
      head = +""
      until head.end_with?("\r\n\r\n")
        line = socket.gets or return # the client closed, or gave up, e.g. on the certificate
        head << line
      end
      socket.read(head[/^content-length: *(\d+)/i, 1].to_i)
      record[:heads] << head
      record[:locals] << raw.local_address.ip_address
      record[:connections] << number
      return if once && served == 1

      socket.write("HTTP/1.1 200 OK\r\nX-DD-Answered-By: target\r\nX-DD-Target-Outcome: delivered\r\n" \
        "Content-Length: 2\r\n\r\nok")
      served += 1
    end
  rescue IOError, SystemCallError, OpenSSL::SSL::SSLError
    nil
  ensure
    socket.close
  end

  # @return [OpenSSL::SSL::SSLContext] a server context with a certificate for +san+ from the test CA
  def tls(san)
    context = OpenSSL::SSL::SSLContext.new
    context.cert = TestCA.issue(san)
    context.key = TestCA::KEY
    context
  end

  # A certificate authority the client trusts for these tests.
  module TestCA
    KEY = OpenSSL::PKey::RSA.new(2048)
    CERT = OpenSSL::X509::Certificate.new.tap do |cert|
      cert.version = 2
      cert.serial = 1
      cert.subject = cert.issuer = OpenSSL::X509::Name.parse("/CN=DoubleCrawl test CA")
      cert.public_key = KEY.public_key
      cert.not_before = Time.now - 60
      cert.not_after = Time.now + 3600
      extensions = OpenSSL::X509::ExtensionFactory.new(cert, cert)
      cert.add_extension(extensions.create_extension("basicConstraints", "CA:TRUE", true))
      cert.add_extension(extensions.create_extension("keyUsage", "keyCertSign, cRLSign", true))
      cert.add_extension(extensions.create_extension("subjectKeyIdentifier", "hash"))
      cert.sign(KEY, OpenSSL::Digest.new("SHA256"))
    end
    OpenSSL::SSL::SSLContext::DEFAULT_CERT_STORE.add_cert(CERT)

    # @return [OpenSSL::X509::Certificate] a server certificate for +san+ (e.g. "DNS:api.test,IP:10.9.9.9")
    def self.issue(san)
      OpenSSL::X509::Certificate.new.tap do |cert|
        cert.version = 2
        cert.serial = rand(1 << 64)
        cert.subject = OpenSSL::X509::Name.parse("/CN=test server")
        cert.issuer = CERT.subject
        cert.public_key = KEY.public_key
        cert.not_before = Time.now - 60
        cert.not_after = Time.now + 3600
        extensions = OpenSSL::X509::ExtensionFactory.new(CERT, cert)
        cert.add_extension(extensions.create_extension("subjectAltName", san))
        cert.add_extension(extensions.create_extension("extendedKeyUsage", "serverAuth"))
        cert.sign(KEY, OpenSSL::Digest.new("SHA256"))
      end
    end
  end
end
