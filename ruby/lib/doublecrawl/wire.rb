# frozen_string_literal: true

require "json"
require "net/http"
require "timeout"
require "zlib"

module DoubleCrawl
  # @api private
  # Encoding of the service's request body and decoding of the target's answer.
  module Wire
    module_function

    # Decoded bodies larger than this are kept as sent, so a small hostile body cannot exhaust memory.
    MAX_DECODED_BYTES = 16 << 20

    TIMED_OUT = "DoubleCrawl did not answer within the timeout"

    # Socket and protocol failures of an exchange.
    FAILURES = [SystemCallError, IOError, SocketError, OpenSSL::SSL::SSLError, Net::ProtocolError,
      Net::HTTPBadResponse, Net::HTTPHeaderSyntaxError].freeze

    # Sends +request+ to +uri+ and reads the whole answer within +remaining+ seconds, on a pooled session to the
    # same node and base when one is idle (see {Pool}). The error raised carries a +failure+: +:connect+ when no
    # connection was made (TLS handshake included), +:reset+ when it failed after the request may have been
    # written, +:timeout+ when the time ran out. A request is never sent twice: a reused session that fails is
    # a +:reset+ like any other.
    # @param ip [String, nil] connect to this IP, with no proxy; TLS and +Host+ stay the URI's host
    # @param connect_timeout [Numeric, nil] seconds the TCP connect may take, and the TLS handshake after it
    # @return [Net::HTTPResponse]
    # @raise [APITimeoutError] when the time runs out first
    # @raise [APIConnectionError] when the exchange fails
    def transmit(uri, request, remaining, ip: nil, connect_timeout: nil)
      started = Process.clock_gettime(Process::CLOCK_MONOTONIC)
      fail_with(APITimeoutError, TIMED_OUT, :timeout) unless remaining.positive?

      key = [ip, uri.scheme, uri.hostname, uri.port]
      http = POOL.checkout(key) || start(uri, ip, [connect_timeout || remaining, remaining].min, remaining)
      left = remaining - (Process.clock_gettime(Process::CLOCK_MONOTONIC) - started)
      fail_with(APITimeoutError, TIMED_OUT, :timeout) unless left.positive?
      begin
        http.read_timeout = http.write_timeout = left
        # Socket timeouts restart on every read, so a slowly dripping answer would outlive them;
        # Timeout.timeout bounds the whole exchange.
        response = Timeout.timeout(left) { http.request(request) }
        # Cleared first, so an interrupt during the check-in cannot close a session the pool holds.
        pooled, http = http, nil
        POOL.checkin(key, pooled)
        response
      rescue Timeout::Error
        fail_with(APITimeoutError, TIMED_OUT, :timeout)
      rescue *FAILURES => e
        fail_with(APIConnectionError, "could not reach #{where(ip)}: #{e.message}", :reset)
      end
    ensure
      # A session that failed or was interrupted is never reused; the timeout can interrupt Net::HTTP's own
      # cleanup and leave the socket open.
      http.finish if http&.started?
    end

    # @return [Net::HTTP] a started session to +uri+'s host, or to +ip+ when given
    def start(uri, ip, limit, remaining)
      http = ip ? Net::HTTP.new(uri.hostname, uri.port, nil) : Net::HTTP.new(uri.hostname, uri.port)
      http.ipaddr = ip if ip
      http.use_ssl = uri.is_a?(URI::HTTPS)
      # Net::HTTP re-sends only GET, HEAD and other idempotent requests on its own; the caller decides about all.
      http.max_retries = 0
      # Above the pool's own limit, so Net::HTTP never reconnects a pooled session itself.
      http.keep_alive_timeout = Pool::IDLE_TIMEOUT + 1
      http.read_timeout = http.write_timeout = remaining
      connect(http, limit, remaining, ip)
      http
    end

    # Opens the connection: the TCP connect within +limit+ seconds and the TLS handshake within another +limit+
    # (Net::HTTP applies its open timeout to each, and closes the socket when either fails).
    def connect(http, limit, remaining, ip)
      http.open_timeout = limit
      http.start
    rescue Net::OpenTimeout
      fail_with(APITimeoutError, TIMED_OUT, :timeout) if limit >= remaining
      fail_with(APIConnectionError, "could not reach #{where(ip)}: not connected within #{limit} s", :connect)
    rescue *FAILURES => e
      fail_with(APIConnectionError, "could not reach #{where(ip)}: #{e.message}", :connect)
    end

    # @api private
    # Started Net::HTTP sessions, idle between requests, by node IP and base (scheme, host, port): a session is
    # reused only for the node and base it was opened to, and by one thread at a time.
    class Pool
      # Seconds a session may idle and still be reused, well under the server's idle timeout, so a reused
      # session is rarely one the server is closing. Node's SDK uses 4 s too.
      IDLE_TIMEOUT = 4
      # Idle sessions kept per node and base; one more is closed.
      MAX_IDLE = 8

      def initialize
        @lock = Mutex.new
        @idle = {}
        @pid = Process.pid
      end

      # Takes an idle, started session for +key+ out of the pool, and closes the expired sessions of every key.
      # A session that is no longer started is dropped, never handed out: Net::HTTP would reconnect it itself.
      # @return [Net::HTTP, nil] nil when none is idle
      def checkout(key)
        expired = []
        http = @lock.synchronize do
          forget_after_fork
          cutoff = now - IDLE_TIMEOUT
          @idle.each_value { |idle| expired.concat(idle.shift(idle.count { |_, at| at <= cutoff })) }
          session = nil
          while (entry = @idle[key]&.pop)
            break session = entry.first if entry.first.started?
          end
          @idle.delete_if { |_, idle| idle.empty? }
          session
        end
        expired.each { |session, _| close(session) }
        http
      end

      # Puts +http+ back for reuse under +key+, after a complete answer. Closes it instead when Net::HTTP has
      # closed its connection (the server asked to), or the oldest idle session when +key+ has more than MAX_IDLE.
      def checkin(key, http)
        # Net::HTTP keeps no public sign of it: it closes its socket and would reconnect on the next request.
        socket = http.instance_variable_get(:@socket)
        return close(http) if socket.nil? || socket.closed?

        surplus = @lock.synchronize do
          forget_after_fork
          idle = (@idle[key] ||= [])
          idle << [http, now]
          idle.shift.first if idle.size > MAX_IDLE
        end
        close(surplus) if surplus
      end

      private

      # A forked process shares the parent's sockets: it leaves them to the parent and starts empty.
      def forget_after_fork
        return if @pid == Process.pid

        @idle.clear
        @pid = Process.pid
      end

      def close(http)
        http.finish if http.started?
      rescue IOError, SystemCallError, OpenSSL::SSL::SSLError
        nil
      end

      def now
        Process.clock_gettime(Process::CLOCK_MONOTONIC)
      end
    end

    POOL = Pool.new

    def where(ip)
      ip ? "DoubleCrawl at #{ip}" : "DoubleCrawl"
    end

    # Raises +error_class+ with +message+ and +failure+; the error being handled becomes its cause.
    def fail_with(error_class, message, failure)
      error = error_class.new(message)
      error.failure = failure
      raise error
    end

    # @return [String] the JSON body of +POST /request+, keys in wire order, absent ones omitted
    def payload(url, method, headers, body, country, redirect, format, content)
      headers = headers.to_h { |name, value| [name.to_s, Array(value).map(&:to_s)] }
      JSON.generate({
        url: url,
        method: method.to_s.upcase,
        headers: headers,
        # The order the caller gave its headers in, kept by the service for application headers. The service
        # accepts at most 64 names in headerOrder; it places unlisted headers after the listed ones.
        headerOrder: (headers.keys.first(64) unless headers.empty?),
        body: body && [(body.encoding == Encoding::BINARY) ? body : body.encode(Encoding::UTF_8)].pack("m0"),
        country: country&.downcase,
        redirect: (redirect if redirect == "manual"),
        format: format,
        content: content
      }.compact)
    end

    # Decodes a gzip or deflate body and drops content-encoding and content-length from +fields+.
    # Any other encoding, or a body that fails to decode or would decode to more than 16 MiB, is returned as sent.
    # @param fields [Hash{String => Array<String>}] lower-cased header name to values
    # @return [String] the body
    def decode(fields, body)
      decoded =
        case fields["content-encoding"]&.join(",")&.strip&.downcase
        when "gzip" then gunzip(body)
        when "deflate" then inflate(body)
        end
      return body unless decoded

      fields.delete("content-encoding")
      fields.delete("content-length")
      decoded
    end

    # @return [String] the bytes as UTF-8, invalid bytes replaced by U+FFFD
    def utf8(bytes)
      bytes.dup.force_encoding(Encoding::UTF_8).scrub
    end

    # @return [Integer, nil] the header value as an integer, nil when absent or not plain digits (negative,
    #   fractional, signed or with underscores)
    def integer(value)
      value.to_i if value&.match?(/\A\d+\z/)
    end

    def gunzip(body)
      inflate_capped(body, Zlib::MAX_WBITS + 16)
    end

    # Servers send "deflate" both zlib-wrapped, as the spec says, and raw.
    def inflate(body)
      inflate_capped(body, Zlib::MAX_WBITS) || inflate_capped(body, -Zlib::MAX_WBITS)
    end

    # @return [String, nil] the decoded body, nil when it fails to decode, has bytes after its end or would exceed
    #   MAX_DECODED_BYTES
    def inflate_capped(body, window_bits)
      zstream = Zlib::Inflate.new(window_bits)
      decoded = String.new(encoding: Encoding::BINARY)
      zstream.inflate(body) do |chunk|
        decoded << chunk
        return nil if decoded.bytesize > MAX_DECODED_BYTES
      end
      decoded if zstream.finished? && zstream.total_in == body.bytesize
    rescue Zlib::Error
      nil
    ensure
      zstream&.close
    end
  end
end
