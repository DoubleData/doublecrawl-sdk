# frozen_string_literal: true

require "json"
require "net/http"
require "securerandom"
require "uri"

module DoubleCrawl
  # Entry point of the SDK.
  #
  #   client = DoubleCrawl::Client.new(api_key: "ddr_...")
  #   page = client.fetch("https://example.com/")
  #   page.raise_for_outcome.text
  class Client
    # Default fetch API base URL.
    DEFAULT_BASE_URL = "https://api.doublecrawl.com"
    # Smallest fetch timeout accepted, in seconds.
    MIN_TIMEOUT = 90

    ID_LENGTH = 128
    ID = /\A[A-Za-z0-9._-]{1,#{ID_LENGTH}}\z/
    HEADER_NAME = /\A[!#$%&'*+.^_`|~0-9A-Za-z-]+\z/
    IDEMPOTENT = %w[GET HEAD].freeze
    # Whitespace and control characters are refused anywhere in a URL or key.
    UNSAFE = /[ \x00-\x1f\x7f]/
    TIMEOUT_RULE = "timeout must be at least #{MIN_TIMEOUT} s: the service spends up to 85 s per request"
    private_constant :ID_LENGTH, :ID, :HEADER_NAME, :IDEMPOTENT, :UNSAFE, :TIMEOUT_RULE

    # @param api_key [String, nil] fetch API key; when nil or empty, +ENV["DOUBLECRAWL_API_KEY"]+
    # @param billing_key [String, nil] Billing API key; when nil or empty, +ENV["DOUBLECRAWL_BILLING_KEY"]+
    # @param base_url [String] fetch API base URL
    # @param billing_base_url [String] Billing API base URL
    # @param timeout [Numeric] seconds a whole fetch call may take, retries included; at least 90
    # @param max_retries [Integer] 0 or more: how often a failed call is retried. For fetch only these failures are, and
    #   only while at least 90 s of the timeout remain after a 1 s pause: connection refused; for GET and HEAD
    #   also a reset connection, a 5xx without X-DD-Answered-By, or the service's own 500; +502 target_unreached+
    #   with +X-DD-Retry-After-Ms: 0+. Never an answer whose +X-DD-Session-State+ is +rotated+. Any other failure
    #   carries +retry_after_ms+ instead. See {Billing} for its retries.
    # @param billing_timeout [Numeric] seconds a whole Billing call may take, retries included; above 0
    # @param nodes [Array<String>, nil] IPv4 addresses of the API servers +fetch+ uses instead of finding them;
    #   +[]+ sends by hostname. See the README's "Connections"
    # @raise [ConfigurationError] when an option is out of range or not of its type, a base URL is not an
    #   absolute http or https URL, a key holds whitespace or control characters, or +nodes+ is not an Array of
    #   IPv4 addresses
    def initialize(api_key: nil, billing_key: nil, base_url: DEFAULT_BASE_URL,
      billing_base_url: Billing::DEFAULT_BASE_URL, timeout: 95, max_retries: 1, billing_timeout: 30, nodes: nil)
      @base_url = base_uri(base_url, "base_url")
      @request_uri = URI("#{@base_url}/request")
      misconfigured("nodes must be an Array of IPv4 addresses such as \"192.0.2.10\"") unless nodes.nil? || ipv4_list?(nodes)
      billing_base_url = base_uri(billing_base_url, "billing_base_url")
      misconfigured(TIMEOUT_RULE) unless timeout?(timeout)
      misconfigured("billing_timeout must be a finite number above 0") unless billing_timeout.is_a?(Numeric) && billing_timeout.finite? && billing_timeout.positive?
      misconfigured("max_retries must be an Integer of 0 or more") unless max_retries.is_a?(Integer) && max_retries >= 0

      @api_key = key(api_key, "api_key", "DOUBLECRAWL_API_KEY")
      @timeout = timeout
      @max_retries = max_retries
      @billing = Billing.new(key: key(billing_key, "billing_key", "DOUBLECRAWL_BILLING_KEY"), base_url: billing_base_url,
        timeout: billing_timeout, max_retries: max_retries)
      @route = route(nodes)
    end

    # @return [Billing] the account's balance, usage, invoices, keys and agents
    attr_reader :billing

    # Fetches a URL through DoubleCrawl.
    #
    # @param url [String] absolute http or https URL, sent exactly as given (non-ASCII allowed; whitespace and
    #   control characters not)
    # @param method [String] HTTP method, sent upper-cased; empty means GET
    # @param headers [Hash{String => String, Array<String>}, nil] headers for the target; an array sends each
    #   value in order, and the order of the names is sent too
    # @param body [String, nil] request body; a non-binary string is sent as UTF-8
    # @param country [String, nil] two-letter country code; sent, takes effect when the service honours it
    # @param session_id [String, nil] runs the request in this session
    # @param redirect [String, nil] +"follow"+ (default) or +"manual"+
    # @param request_id [String, nil] id for the request; random when omitted
    # @param timeout [Numeric, nil] overrides the client's timeout for this call; at least 90
    # @param format [String, nil] +"raw"+ (default) or +"markdown"+; see {Page#format} for what came back
    # @param content [String, nil] +"full"+ (default) or +"main"+, the page without its menus, header and
    #   footer; needs +format: "markdown"+
    # @return [Page] the target's answer, whatever its status
    # @raise [ValidationError] an argument is invalid; nothing was sent
    # @raise [ConfigurationError] no API key is set
    # @raise [APIError] the service answered with an error
    # @raise [APIConnectionError] the service could not be reached
    def fetch(url, method: "GET", headers: {}, body: nil, country: nil, session_id: nil, redirect: nil,
      request_id: nil, timeout: nil, format: nil, content: nil)
      headers ||= {}
      validate(url, method, headers, body, country, session_id, redirect, request_id, timeout, format, content)
      method = "GET" if method.empty?
      unless @api_key
        raise ConfigurationError,
          "no API key: pass api_key: or set DOUBLECRAWL_API_KEY (create one at https://app.doublecrawl.com/keys)"
      end

      payload = payload(url, method, headers, body, country, redirect, format, content)
      deadline = deadline(timeout || @timeout)
      request_id ||= SecureRandom.hex(16)
      idempotent = IDEMPOTENT.include?(method.upcase)
      attempt = 0
      previous = nil
      loop do
        call = Route::Call.new(session_id, deadline, attempt.zero?, previous)
        result = exchange(payload, retry_id(request_id, attempt), call, idempotent)
        return result if result.is_a?(Page)

        delay = retry_delay(attempt, deadline)
        raise result unless delay

        wait(delay)
        attempt += 1
        previous = result
      end
    end

    # Leaves the key out.
    def inspect
      "#<#{self.class} base_url=#{@base_url.inspect}>"
    end

    private

    def validate(url, method, headers, body, country, session_id, redirect, request_id, timeout, format, content)
      invalid("url must be an absolute http or https URL") unless absolute_http?(url)
      invalid("method must be a String") unless method.is_a?(String)
      invalid("headers must be a Hash") unless headers.is_a?(Hash)
      headers.each do |name, value|
        invalid("invalid header name #{name.inspect}") unless HEADER_NAME.match?(name.to_s)
        invalid("header #{name} must be a String or an Array of Strings") unless Array(value).all?(String)
      end
      invalid("body must be a String in a valid encoding; use a binary String for raw bytes") unless body.nil? || text?(body)
      invalid("country must be a two-letter code") unless country.nil? || matches?(/\A[A-Za-z]{2}\z/, country)
      invalid("session_id must be 1-128 characters of [A-Za-z0-9._-]") unless session_id.nil? || matches?(ID, session_id)
      invalid("redirect must be \"follow\" or \"manual\"") unless [nil, "follow", "manual"].include?(redirect)
      invalid("format must be \"raw\" or \"markdown\"") unless [nil, "raw", "markdown"].include?(format)
      invalid("content must be \"full\" or \"main\"") unless [nil, "full", "main"].include?(content)
      invalid("content \"main\" needs format \"markdown\"") if content == "main" && format != "markdown"
      invalid("request_id must be 1-128 characters of [A-Za-z0-9._-]") unless request_id.nil? || matches?(ID, request_id)
      invalid(TIMEOUT_RULE) unless timeout.nil? || timeout?(timeout)
    end

    def text?(value)
      value.is_a?(String) && value.valid_encoding?
    end

    def matches?(pattern, value)
      value.is_a?(String) && pattern.match?(value)
    end

    def timeout?(value)
      value.is_a?(Numeric) && value.finite? && value >= MIN_TIMEOUT
    end

    # Binary strings with non-ASCII bytes pass the checks above but cannot become JSON text.
    def payload(...)
      Wire.payload(...)
    rescue EncodingError, JSON::JSONError
      invalid("url, method and headers must be text: binary strings with non-ASCII bytes cannot be sent")
    end

    # Surrounding whitespace, such as the CR of a CRLF .env file, is dropped. The message names where the
    # key came from, never the key.
    def key(value, option, variable)
      key = [value, ENV[variable]].map { |candidate| text?(candidate) ? candidate.strip : candidate }
        .find { |candidate| !candidate.to_s.empty? }
      return key if key.nil? || (text?(key) && !UNSAFE.match?(key))

      misconfigured("#{option} or #{variable} is not a valid key: a String without whitespace or control characters")
    end

    # Parsed once here, so a base URL Net::HTTP cannot use fails when the client is built, not on each call.
    # @return [String] the base URL without a trailing slash
    def base_uri(value, name)
      misconfigured("#{name} must be an absolute http or https URL") unless absolute_http?(value)
      misconfigured("#{name} must not have a query or fragment") if value.match?(/[?#]/)
      URI(value)
      value.chomp("/")
    rescue URI::InvalidURIError
      misconfigured("#{name} must be an absolute http or https URL with only ASCII characters and valid percent-escapes")
    end

    def misconfigured(message)
      raise ConfigurationError, message
    end

    # Only the scheme, the host, the port (1-65535 when given) and the absence of whitespace and control
    # characters are checked: a strict parser would reject URLs the service accepts, such as non-ASCII ones
    # or stray percent signs.
    def absolute_http?(url)
      return false unless text?(url) && !UNSAFE.match?(url)

      authority = url[%r{\Ahttps?://([^/?#]*)}i, 1].to_s.sub(/\A.*@/, "")
      host, port = authority.match(/\A(\[[^\]]*\]|[^:]*)(?::(.*))?\z/).captures
      !host.empty? && (port.nil? || port.empty? || (/\A\d{1,5}\z/.match?(port) && (1..65_535).cover?(port.to_i)))
    end

    def invalid(message)
      raise ValidationError, message
    end

    def deadline(timeout)
      now + timeout
    end

    def now
      Process.clock_gettime(Process::CLOCK_MONOTONIC)
    end

    def wait(seconds)
      sleep(seconds)
    end

    def retry_id(request_id, attempt)
      return request_id if attempt.zero?

      suffix = ".r#{attempt}"
      request_id[0, ID_LENGTH - suffix.size] + suffix
    end

    # A retry pauses about 1 s and must leave the service its full time per request.
    def retry_delay(attempt, deadline)
      delay = rand(0.8..1.2)
      delay if attempt < @max_retries && deadline - now - delay >= MIN_TIMEOUT
    end

    # @return [Page, Error] the page, or an error worth retrying at once; any other error is raised
    def exchange(payload, request_id, call, idempotent)
      response = post(payload, request_id, call)
    rescue APIConnectionError => e
      retry_connection?(e, idempotent) ? e : raise
    else
      answer(response, idempotent)
    end

    # A refused connection, for any method; a broken one, or one not made in time, for GET and HEAD. No usable
    # API server, as its last node's error would be, and as a refused connection when no node was tried. Never a
    # call that ran out of time.
    def retry_connection?(error, idempotent)
      return false if error.is_a?(APITimeoutError)

      if error.is_a?(APIUnavailableError)
        return error.cause.is_a?(APIConnectionError) ? retry_connection?(error.cause, idempotent) : true
      end

      case error.cause
      when Errno::ECONNREFUSED then true
      when Errno::ECONNRESET, Errno::EPIPE, EOFError, Net::OpenTimeout then idempotent
      else false
      end
    end

    def post(payload, request_id, call)
      uri = @request_uri
      # The answer carries the target's Content-Encoding; identity keeps Net::HTTP from inflating it.
      request = Net::HTTP::Post.new(uri, "Accept-Encoding" => "identity")
      request["Authorization"] = "Bearer #{@api_key}"
      request["Content-Type"] = "application/json"
      request["User-Agent"] = USER_AGENT
      request["X-DD-Request-Id"] = request_id
      request["X-DD-Session-Id"] = call.session_id if call.session_id
      request.body = payload
      send_to = ->(ip) { Wire.transmit(uri, request, call.deadline - now, ip: ip, connect_timeout: Nodes::CONNECT_TIMEOUT) }
      return send_to.call(nil) if @route.nil? || proxied?

      @route.deliver(call) { |ip| send_to.call(ip) }
    end

    # Routing over the API servers: for an https base URL with a hostname, or for the +nodes+ given; never with
    # +nodes: []+.
    # @return [Route, nil]
    def route(nodes)
      host = @request_uri.hostname
      if nodes.nil?
        return unless @request_uri.is_a?(URI::HTTPS) && dns_name?(host)
      elsif nodes.empty?
        return
      end

      Route.new(host, nodes&.dup, ->(ip) { ask_nodes(ip) }, now: -> { now })
    end

    def ipv4_list?(value)
      value.is_a?(Array) && value.all? { |ip| Nodes.ipv4?(ip) }
    end

    def dns_name?(host)
      !host.casecmp?("localhost") && !Resolv::IPv4::Regex.match?(host) && !Resolv::IPv6::Regex.match?(host)
    end

    # Whether Net::HTTP would send to the base URL through a proxy from the environment (+http_proxy+, unless
    # +no_proxy+ excludes the host).
    def proxied?
      Net::HTTP.new(@request_uri.hostname, @request_uri.port).proxy?
    end

    # Asks the API server at +ip+ for the current nodes.
    # @return [Array<String>, :not_served, nil] see {Nodes.read_answer}
    def ask_nodes(ip)
      return unless @api_key

      uri = URI("#{@base_url}/nodes")
      request = Net::HTTP::Get.new(uri, "Accept-Encoding" => "identity")
      request["Authorization"] = "Bearer #{@api_key}"
      request["User-Agent"] = USER_AGENT
      response = Wire.transmit(uri, request, Route::NODES_TIMEOUT, ip: ip, connect_timeout: Route::NODES_CONNECT_TIMEOUT)
      Nodes.read_answer(response.code.to_i, response.to_hash, response.body.to_s.b)
    end

    def answer(response, idempotent)
      status = response.code.to_i
      fields = response.to_hash
      body = response.body.to_s.b
      case fields["x-dd-answered-by"]&.first
      when "target"
        body = Wire.decode(fields, body)
        Page.new(status, Headers.new(fields), body)
      when "double-router"
        headers = Headers.new(fields)
        error = service_error(status, headers, body)
        retry_now?(error, headers, idempotent) ? error : raise(error)
      else
        error = APIConnectionError.new("HTTP #{status} answered without X-DD-Answered-By", status: status)
        (idempotent && status >= 500) ? error : raise(error)
      end
    end

    # Only the service's own X-DD-Retry-After-Ms: 0 says "now"; a Retry-After of 0 does not. A rotated
    # session is never sent again: the caller decides whether to go on under the new identity.
    def retry_now?(error, headers, idempotent)
      return false if headers["X-DD-Session-State"] == "rotated"

      case error
      when TargetUnreachedError then Wire.integer(headers["X-DD-Retry-After-Ms"]) == 0
      when ServerError then idempotent && error.status == 500
      else false
      end
    end

    def service_error(status, headers, body)
      data = begin
        JSON.parse(Wire.utf8(body))
      rescue JSON::ParserError
        nil
      end
      data = {} unless data.is_a?(Hash) && data["code"].is_a?(String)
      code = data["code"].to_s.empty? ? "unknown" : data["code"]
      message = (data["error"].is_a?(String) && !data["error"].empty?) ? data["error"] : code
      retry_after = Wire.integer(headers["Retry-After"])
      APIError.class_for(status, code).new(message, status: status, code: code,
        request_id: headers["X-DD-Request-Id"] || data["requestId"],
        retry_after_ms: Wire.integer(headers["X-DD-Retry-After-Ms"]) || (retry_after && retry_after * 1000))
    end
  end
end
