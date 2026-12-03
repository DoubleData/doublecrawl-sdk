# frozen_string_literal: true

require "date"
require "json"
require "net/http"
require "uri"

module DoubleCrawl
  # The account's balance, usage, invoices, keys and agents: +client.billing+.
  #
  # Each call may take the client's +billing_timeout+ in all, retries included. 429 and 503 are retried
  # up to the client's +max_retries+, after the +Retry-After+ the API gives (else 1 s, then 2 s, ...;
  # at most 30 s each), while that wait and a second more fit in the time left.
  #
  # Every method raises {ConfigurationError} when no billing key is set, {APIError} when the Billing API
  # refuses, {APITimeoutError} when the time runs out and {APIConnectionError} when it cannot be reached.
  class Billing
    # Default Billing API base URL.
    DEFAULT_BASE_URL = "https://app.doublecrawl.com/api/v1"

    MAX_WAIT = 30
    private_constant :MAX_WAIT

    # @api private
    def initialize(key:, base_url:, timeout:, max_retries:)
      @key = key
      @base_url = base_url.chomp("/")
      @timeout = timeout
      @max_retries = max_retries
    end

    # @return [Balance] the account's credits and the lots they come from
    def balance
      get("balance") { |data| Balance.parse(data) }
    end

    # Requests and credits per key and agent over UTC days.
    #
    # Without +from+ and +to+ the API reports the last 30 days, today included.
    #
    # @param from [Date, Time, nil] first day, inclusive; defaults to 30 days before +to+. A Time counts by its
    #   own zone's day, so pass a UTC Time (or a Date) for a UTC day.
    # @param to [Date, Time, nil] day after the last, exclusive; defaults to tomorrow
    # @param by_day [Boolean] split each key's and agent's usage per day
    # @return [Usage]
    # @raise [ValidationError] when +from+ or +to+ is not a Date or Time; nothing was sent
    def usage(from: nil, to: nil, by_day: false)
      query = {from: day(from, "from"), to: day(to, "to"), by: ("day" if by_day)}.compact
      get("usage", query) { |data| Usage.parse(data) }
    end

    # @param cursor [String, nil] a previous page's {InvoicePage#next_cursor}
    # @return [InvoicePage] a page of invoices, newest first
    def invoices(cursor: nil)
      get("invoices", {cursor: cursor}.compact) { |data| InvoicePage.parse(data) }
    end

    # @return [Array<Key>] the account's fetch API keys
    def keys
      get("keys") { |data| Models.list(data.fetch("items"), Key) }
    end

    # @return [Array<Agent>] the coding agents connected to the account
    def agents
      get("agents") { |data| Models.list(data.fetch("items"), Agent) }
    end

    # Leaves the key out.
    def inspect
      "#<#{self.class} base_url=#{@base_url.inspect}>"
    end

    private

    def day(value, name)
      return if value.nil?
      raise ValidationError, "#{name} must be a Date or a Time" unless value.is_a?(Date) || value.is_a?(Time)

      value.strftime("%Y-%m-%d")
    end

    def get(path, query = {}, &parse)
      unless @key
        raise ConfigurationError,
          "no billing key: pass billing_key: or set DOUBLECRAWL_BILLING_KEY (create one at https://app.doublecrawl.com/keys)"
      end

      uri = URI("#{@base_url}/#{path}")
      uri.query = URI.encode_www_form(query) unless query.empty?
      deadline = now + @timeout
      attempt = 0
      loop do
        response = Wire.transmit(uri, request(uri), deadline - now)
        return result(response, &parse) if response.is_a?(Net::HTTPSuccess)

        delay = retry_delay(response, attempt, deadline)
        raise problem(response) unless delay

        wait(delay)
        attempt += 1
      end
    end

    def request(uri)
      Net::HTTP::Get.new(uri, "Accept" => "application/json", "Authorization" => "Bearer #{@key}",
        "User-Agent" => USER_AGENT)
    end

    def result(response)
      data = JSON.parse(response.body.to_s)
      return yield(data) if data.is_a?(Hash)

      raise unexpected(response)
    rescue JSON::ParserError, TypeError, ArgumentError, KeyError
      raise unexpected(response)
    end

    def unexpected(response)
      APIConnectionError.new("Billing API answered #{response.code} with an unexpected body", status: response.code.to_i)
    end

    def problem(response)
      status = response.code.to_i
      data = begin
        JSON.parse(response.body.to_s)
      rescue JSON::ParserError
        nil
      end
      data = {} unless data.is_a?(Hash)
      code = data["code"].is_a?(String) ? data["code"] : "unknown"
      title, detail = data.values_at("title", "detail")
      message = (title.is_a?(String) && !title.empty?) ? title : code
      message += ": #{detail}" if detail.is_a?(String) && !detail.empty?
      seconds = Wire.integer(response["Retry-After"])
      APIError.class_for(status, code).new(message, status: status, code: code,
        retry_after_ms: seconds && seconds * 1000)
    end

    # Retrying stops when the wait and a second for the answer would pass the deadline, so the caller
    # gets the API's error rather than a timeout.
    def retry_delay(response, attempt, deadline)
      return unless attempt < @max_retries && [429, 503].include?(response.code.to_i)

      delay = [Wire.integer(response["Retry-After"]) || 2**attempt, MAX_WAIT].min
      delay if now + delay + 1 <= deadline
    end

    def now
      Process.clock_gettime(Process::CLOCK_MONOTONIC)
    end

    def wait(seconds)
      sleep(seconds)
    end
  end
end
