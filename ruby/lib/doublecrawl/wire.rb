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

    # Sends +request+ to +uri+ and reads the whole answer within +remaining+ seconds. The error raised carries a
    # +failure+: +:connect+ when no connection was made (TLS handshake included), +:reset+ when it failed
    # after the request may have been written, +:timeout+ when the time ran out.
    # @param ip [String, nil] connect to this IP, with no proxy; TLS and +Host+ stay the URI's host
    # @param connect_timeout [Numeric, nil] seconds the TCP connect may take, and the TLS handshake after it
    # @return [Net::HTTPResponse]
    # @raise [APITimeoutError] when the time runs out first
    # @raise [APIConnectionError] when the exchange fails
    def transmit(uri, request, remaining, ip: nil, connect_timeout: nil)
      started = Process.clock_gettime(Process::CLOCK_MONOTONIC)
      fail_with(APITimeoutError, TIMED_OUT, :timeout) unless remaining.positive?

      http = ip ? Net::HTTP.new(uri.hostname, uri.port, nil) : Net::HTTP.new(uri.hostname, uri.port)
      http.ipaddr = ip if ip
      http.use_ssl = uri.is_a?(URI::HTTPS)
      http.max_retries = 0 # the caller decides about retries
      http.read_timeout = http.write_timeout = remaining
      connect(http, [connect_timeout || remaining, remaining].min, remaining, ip)
      left = remaining - (Process.clock_gettime(Process::CLOCK_MONOTONIC) - started)
      fail_with(APITimeoutError, TIMED_OUT, :timeout) unless left.positive?
      begin
        http.read_timeout = http.write_timeout = left
        # Socket timeouts restart on every read, so a slowly dripping answer would outlive them;
        # Timeout.timeout bounds the whole exchange.
        Timeout.timeout(left) { http.request(request) }
      rescue Timeout::Error
        fail_with(APITimeoutError, TIMED_OUT, :timeout)
      rescue *FAILURES => e
        fail_with(APIConnectionError, "could not reach #{where(ip)}: #{e.message}", :reset)
      end
    ensure
      # The timeout can interrupt Net::HTTP's own cleanup and leave the socket open.
      http.finish if http&.started?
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
    def payload(url, method, headers, body, country, redirect)
      headers = headers.to_h { |name, value| [name.to_s, Array(value).map(&:to_s)] }
      JSON.generate({
        url: url,
        method: method.to_s.upcase,
        headers: headers,
        # The order the caller gave its headers in, kept by the service for application headers. The router
        # rejects more than 64 names (maxHeaderOrderEntries); it places unlisted headers after the listed ones.
        headerOrder: (headers.keys.first(64) unless headers.empty?),
        body: body && [(body.encoding == Encoding::BINARY) ? body : body.encode(Encoding::UTF_8)].pack("m0"),
        country: country&.downcase,
        redirect: (redirect if redirect == "manual")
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
