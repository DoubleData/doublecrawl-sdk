# frozen_string_literal: true

module DoubleCrawl
  # @api private
  # Sends a fetch over the API servers: picks a node per send, fails over when a node was never reached, queues
  # calls while none is usable, and refreshes the node set on a background thread. Safe to share between threads.
  class Route
    # The longest a call waits in the queue for a usable node.
    QUEUE_WAIT = 10
    # Most calls of one client waiting in the queue; past it a call fails at once.
    QUEUE_MAX = 1000
    # Keeps what follows a wait clear of the attempt floor by more than timer jitter.
    FLOOR_MARGIN = 0.05
    # Limits of a +/nodes+ request: a hung node must not stall the refresh every call shares.
    NODES_TIMEOUT = 5
    NODES_CONNECT_TIMEOUT = 2

    # One send: +deadline+ in seconds of the route's clock; the call's first send is exempt from the attempt floor;
    # +previous+ is the error the retry policy re-sends after, the cause of an +unavailable+ before any node was
    # tried.
    Call = Struct.new(:session_id, :deadline, :first_send, :previous)

    # @return [Integer] calls waiting in the queue
    attr_reader :waiting

    # @param host [String] the base URL's host, resolved for its A records
    # @param fixed [Array<String>, nil] a fixed set (the +nodes+ option): no discovery
    # @param fetch_nodes [#call] asks one node for +/nodes+; returns what {Nodes.read_answer} returns, or raises
    def initialize(host, fixed, fetch_nodes, lookup: Nodes.method(:lookup),
      now: -> { Process.clock_gettime(Process::CLOCK_MONOTONIC) }, random: Random)
      @host = host
      @fixed = !fixed.nil?
      @nodes = NodeSet.new(fixed || [])
      @fetch_nodes = fetch_nodes
      @lookup = lookup
      @now = now
      @selector = Selector.new(-> { @nodes.ips }, now: now, random: random)
      @lock = Mutex.new
      @released = ConditionVariable.new
      @generation = 0
      @waiting = 0
      @refreshing = false
      @thread = nil
    end

    # Sends through the nodes in order, yielding each node's IP to the block that sends; by hostname (yielding
    # nil) while no node is known.
    # @return the block's result
    # @raise [APIUnavailableError] when no node was usable
    def deliver(call)
      first, thread = @lock.synchronize { [@nodes.last_refresh.nil? && @nodes.ips.empty?, refresh || @thread] }
      # Only the first calls wait, for the first lookup, at most the connect timeout.
      thread.join(Nodes::CONNECT_TIMEOUT) if first && thread
      order = @lock.synchronize do
        refresh
        @selector.order(call.session_id) unless @nodes.ips.empty?
      end
      # Discovery never fails a call: with no node known, by hostname.
      return yield(nil) unless order

      exempt = call.first_send
      last = call.previous
      loop do
        generation = @lock.synchronize { @generation }
        tried = []
        order.each do |ip|
          unavailable(below_floor, last) if !exempt && call.deadline - @now.call < Client::MIN_TIMEOUT
          exempt = false
          tried << ip
          begin
            out = yield(ip)
          rescue APIConnectionError => e
            raise unless @lock.synchronize { failed(ip, e) }

            # Never reached: the next node gets the same request, nothing of it was seen.
            last = e
            next
          end
          @lock.synchronize { @selector.succeeded(ip) }
          return out
        end
        # A send after a wait is never the call's first: the floor applies.
        exempt = false
        order = wait(call, last, tried, generation)
      end
    end

    private

    # Health after a failed send to +ip+.
    # @return [Boolean] whether to fail over to the next node
    def failed(ip, error)
      case error.failure
      when :connect
        refresh if @selector.eject(ip, :connect)
        true
      when :reset
        refresh if @selector.eject(ip, :reset)
        false
      when :timeout
        refresh if @selector.timed_out(ip)
        false
      else false
      end
    end

    # Waits for a backoff to end, the set to change or a node to answer +/nodes+ since +generation+ (taken before
    # the call's last pass), then returns every node. A wait that runs out with the floor left returns the nodes
    # that never acted on a call; otherwise +unavailable+.
    #
    # Before any wait, only a usable node that the last pass did not try (+tried+) returns at once: a node it tried
    # waits for a release even when another call's success made it usable again, or the call would go round the
    # nodes, opening connects, until its floor.
    def wait(call, last, tried, generation)
      @lock.synchronize do
        now = @now.call
        ends = [now + QUEUE_WAIT, call.deadline - Client::MIN_TIMEOUT - FLOOR_MARGIN].min
        unavailable(below_floor, last) if ends <= now
        unavailable("#{QUEUE_MAX} calls already wait for one", last) if @waiting >= QUEUE_MAX
        @waiting += 1
        waited = false
        begin
          loop do
            refresh
            usable = @selector.order(nil)
            usable -= tried unless waited
            return @selector.all(call.session_id) if @generation != generation || !usable.empty?

            now = @now.call
            break if now >= ends

            @released.wait(@lock, [ends, @selector.next_expiry || ends].min - now)
            waited = true
          end
          if call.deadline - @now.call >= Client::MIN_TIMEOUT
            probe = @selector.probeable(call.session_id)
            return probe unless probe.empty?
          end
          unavailable("none came back while the call waited", last)
        ensure
          @waiting -= 1
        end
      end
    end

    def unavailable(why, last)
      raise APIUnavailableError, "could not connect to #{@host}: #{why}; retry later", cause: last
    end

    def below_floor
      "less than #{Client::MIN_TIMEOUT} s of the call's timeout left"
    end

    # Wakes the queued calls.
    def release
      @generation += 1
      @released.broadcast
    end

    # Starts a refresh on a background thread when one is due; never waited on by a call but the first. At most
    # one runs at a time. Runs under the lock.
    # @return [Thread, nil] the thread it started
    def refresh
      urgent = !@selector.next_expiry.nil? || @waiting.positive?
      return if @fixed || @refreshing || !@nodes.due?(urgent, @now.call)

      @refreshing = true
      @thread = Thread.new { run_refresh }
      # The thread waits for the lock this method holds, so these apply before it runs.
      @thread.report_on_exception = false
      @thread.name = "doublecrawl-nodes"
      @thread
    end

    # Asks the nodes for +/nodes+ in turn (usable first) until one answers a list or not served; without a list,
    # DNS. Discovery never fails a call: errors leave the set as it was.
    def run_refresh
      not_served = nil
      usable, others = @lock.synchronize do
        ready = @selector.order(nil)
        @nodes.ips.partition { |ip| ready.include?(ip) }
      end
      (usable + others).each do |ip|
        answer = begin
          @fetch_nodes.call(ip)
        rescue
          next
        end
        next if answer.nil?

        @lock.synchronize { release if @selector.reachable(ip) }
        if answer == :not_served
          not_served = true
          break
        end
        next if answer.empty?

        not_served = false
        return apply(answer)
      end
      apply(@lookup.call(@host))
    rescue
      nil # the next refresh tries again
    ensure
      @lock.synchronize do
        @nodes.not_served = not_served unless not_served.nil?
        @nodes.last_refresh = @now.call
        @refreshing = false
      end
    end

    def apply(ips)
      @lock.synchronize do
        next unless @nodes.merge(ips)

        @selector.prune
        release
      end
    end
  end
end
