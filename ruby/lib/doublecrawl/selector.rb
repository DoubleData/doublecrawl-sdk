# frozen_string_literal: true

module DoubleCrawl
  # @api private
  # Orders router nodes for a call (rendezvous hashing per session, else random) and tracks their health. Times
  # are seconds of +now+. Not thread-safe: its {Route} guards it.
  class Selector
    # Backoff of an ejection by consecutive-ejection streak; the last one repeats.
    BACKOFF = [5, 10, 20, 60].freeze
    # A timeout on a node that succeeded this recently is not a black hole.
    BLACK_HOLE_WINDOW = 10

    Health = Struct.new(:streak, :until, :reason, :last_success)
    FNV_OFFSET = 0xcbf29ce484222325
    FNV_PRIME = 0x100000001b3
    MASK = 0xffffffffffffffff
    private_constant :Health, :FNV_OFFSET, :FNV_PRIME, :MASK

    # @param current [#call] the current node IPs
    def initialize(current, now: -> { Process.clock_gettime(Process::CLOCK_MONOTONIC) }, random: Random)
      @current = current
      @now = now
      @random = random
      @health = {}
    end

    # @return [Array<String>] the usable nodes, in the order a call tries them
    def order(session_id)
      sorted(@current.call.select { |ip| usable?(ip) }, session_id)
    end

    # @return [Array<String>] every node, ejected ones too
    def all(session_id)
      sorted(@current.call, session_id)
    end

    # @return [Array<String>] usable nodes and those ejected only for never being reached: none of them can have
    #   acted on a call
    def probeable(session_id)
      sorted(@current.call.select { |ip| usable?(ip) || health(ip).reason == :connect }, session_id)
    end

    # Starts a backoff.
    # @param reason [Symbol] +:connect+, +:reset+ or +:black_hole+
    # @return [Boolean] false, changing nothing, inside a backoff already running
    def eject(ip, reason)
      now = @now.call
      h = (@health[ip] ||= Health.new(0, 0, nil, nil))
      return false if h.until > now

      h.streak += 1
      h.until = now + BACKOFF[[h.streak, BACKOFF.size].min - 1]
      h.reason = reason
      true
    end

    # Ends any backoff and resets the streak, also inside a running backoff.
    def succeeded(ip)
      @health[ip] = Health.new(0, 0, nil, @now.call)
    end

    # The node answered +/nodes+: ends a +:connect+ ejection and resets its streak; other ejections stand. Not a
    # success for {#timed_out}.
    # @return [Boolean] whether it ended a running backoff
    def reachable(ip)
      h = @health[ip]
      return false unless h&.reason == :connect

      running = h.until > @now.call
      h.streak = 0
      h.until = 0
      h.reason = nil
      running
    end

    # A call to the node timed out: ejects it as a black hole unless it succeeded in the last 10 s.
    # @return [Boolean] whether it was ejected
    def timed_out(ip)
      last = health(ip).last_success
      return false if last && @now.call - last <= BLACK_HOLE_WINDOW

      eject(ip, :black_hole)
    end

    # @return [Numeric, nil] when the earliest running backoff ends, nil when none runs
    def next_expiry
      now = @now.call
      @current.call.map { |ip| health(ip).until }.select { |ends| ends > now }.min
    end

    # Drops the state of nodes no longer in the set.
    def prune
      live = @current.call
      @health.select! { |ip, _| live.include?(ip) }
    end

    private

    def health(ip)
      @health[ip] || Health.new(0, 0, nil, nil)
    end

    def usable?(ip)
      health(ip).until <= @now.call
    end

    def sorted(ips, session_id)
      return ips.shuffle(random: @random) if session_id.nil?

      weights = ips.to_h { |ip| [ip, fnv1a64("#{session_id}\0#{ip}")] }
      # Weight descending, ties by IP ascending.
      ips.sort { |a, b| (weights[b] <=> weights[a]).nonzero? || a <=> b }
    end

    def fnv1a64(text)
      text.encode(Encoding::UTF_8).each_byte.reduce(FNV_OFFSET) { |h, byte| ((h ^ byte) * FNV_PRIME) & MASK }
    end
  end
end
