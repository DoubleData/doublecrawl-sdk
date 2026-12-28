# frozen_string_literal: true

require "json"

module DoubleCrawl
  # Read-only, case-insensitive, multi-value HTTP headers.
  class Headers
    include Enumerable

    # @api private
    # @param fields [Hash{String => Array<String>}] header name to values
    def initialize(fields)
      @fields = fields.to_h { |name, values| [name.downcase, values.map(&:freeze).freeze] }.freeze
    end

    # @param name [String] header name, any case
    # @return [String, nil] the header's values joined with ", "
    def [](name)
      get_fields(name)&.join(", ")
    end

    # @param name [String] header name, any case
    # @return [Array<String>, nil] the header's values, one per occurrence (as needed for +Set-Cookie+)
    def get_fields(name)
      @fields[name.to_s.downcase]
    end

    # @param name [String] header name, any case
    # @return [Boolean] whether the header is present
    def key?(name)
      @fields.key?(name.to_s.downcase)
    end

    # Yields each header's lower-cased name and its values, so +to_h+ gives name to values.
    def each(&block)
      return enum_for(:each) unless block

      @fields.each(&block)
    end
  end

  # The target's answer, relayed by DoubleCrawl.
  class Page
    # Values of {#outcome}. New ones may appear: treat any other than delivered and absent as not delivered.
    OUTCOME_DELIVERED = "delivered"
    OUTCOME_ABSENT = "absent"
    OUTCOME_REFUSED = "refused"
    OUTCOME_REQUEST_ERROR = "request_error"
    OUTCOME_UNREACHED = "unreached"

    # Values of {#session_state}.
    SESSION_NEW = "new"
    SESSION_CONTINUED = "continued"
    SESSION_ROTATED = "rotated"

    # @return [Integer] the target's HTTP status
    attr_reader :status
    # @return [Headers] the answer's headers
    attr_reader :headers
    # @return [String] the body bytes (binary, frozen), gzip and deflate already decoded
    attr_reader :body
    # @return [String, nil] the service's verdict as sent, such as +delivered+, +absent+, +refused+, +unreached+
    #   or +request_error+; new values may appear, so treat unknown ones like +refused+. Nil when not sent.
    attr_reader :outcome
    # @return [String, nil] the service's id for the request
    attr_reader :request_id
    # @return [String, nil] the URL that answered, after redirects
    attr_reader :final_url
    # @return [Integer, nil] how many redirects were followed
    attr_reader :redirects
    # @return [String, nil] the session the request ran in
    attr_reader :session_id
    # @return [String, nil] +new+, +continued+ or +rotated+
    attr_reader :session_state
    # @return [Integer, nil] how long to wait before asking again, in milliseconds
    attr_reader :retry_after_ms
    # @return [String, nil] +markdown+ when the body was converted, +raw+ when it is as the website sent it; nil
    #   when Markdown was not asked for. New values may appear.
    attr_reader :format
    # @return [String, nil] why the body is +raw+, such as +not_html+; new values may appear
    attr_reader :format_reason

    # @api private
    def initialize(status, headers, body)
      @status = status
      @headers = headers
      @body = body.freeze
      @outcome = headers["X-DD-Target-Outcome"]
      @request_id = headers["X-DD-Request-Id"]
      @final_url = headers["X-DD-Final-Url"]
      @redirects = Wire.integer(headers["X-DD-Redirects"])
      @session_id = headers["X-DD-Session-Id"]
      @session_state = headers["X-DD-Session-State"]
      @retry_after_ms = Wire.integer(headers["X-DD-Retry-After-Ms"])
      @format = headers["X-DD-Format"]
      @format_reason = headers["X-DD-Format-Reason"]
    end

    # @return [String] the body as UTF-8, invalid bytes replaced by U+FFFD
    def text
      Wire.utf8(body)
    end

    # @return [Object] the body parsed as JSON
    # @raise [JSON::ParserError] when the body is not JSON
    def json
      JSON.parse(text)
    end

    # @return [Page] self when the outcome is +delivered+
    # @raise [AbsentError] when the outcome is +absent+
    # @raise [RefusedError] for any other outcome
    def raise_for_outcome
      return self if outcome == OUTCOME_DELIVERED
      raise AbsentError.new(self) if outcome == OUTCOME_ABSENT
      raise RefusedError.new(self)
    end

    # Leaves out the headers and body bytes.
    def inspect
      "#<#{self.class} status=#{status} outcome=#{outcome.inspect} request_id=#{request_id.inspect} body=#{body.bytesize} bytes>"
    end
  end
end
