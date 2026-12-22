# frozen_string_literal: true

module DoubleCrawl
  # Base class of every error this library raises.
  class Error < StandardError; end

  # An argument was rejected locally; nothing was sent.
  class ValidationError < Error; end

  # A required setting, such as an API key, is missing.
  class ConfigurationError < Error; end

  # The service could not be reached, or something other than the service answered.
  class APIConnectionError < Error
    # @return [Integer, nil] the HTTP status of an answer that did not come from the service
    attr_reader :status

    # @api private
    # @return [Symbol, nil] how a send failed: +:connect+ (never connected), +:reset+ (dropped after the request
    #   may have been written) or +:timeout+
    attr_accessor :failure

    # @param message [String]
    # @param status [Integer, nil] see {#status}
    def initialize(message, status: nil)
      super(message)
      @status = status
    end
  end

  # The service did not answer within the timeout.
  class APITimeoutError < APIConnectionError; end

  # No API server was usable; +cause+ is the last node's error, if any.
  class APIUnavailableError < APIConnectionError; end

  # Raised by {Page#raise_for_outcome} when the target said the resource is absent.
  class AbsentError < Error
    # @return [Page] the target's answer
    attr_reader :page

    # @param page [Page] the target's answer
    def initialize(page)
      super("target answered #{page.status}: absent")
      @page = page
    end
  end

  # Raised by {Page#raise_for_outcome} when the target did not deliver the resource.
  class RefusedError < Error
    # @return [Page] the target's answer
    attr_reader :page

    # @param page [Page] the target's answer
    def initialize(page)
      super("target answered #{page.status}: #{page.outcome || "no outcome"}")
      @page = page
    end
  end

  # The service answered with an error. Its message ends with the status, code and request id.
  class APIError < Error
    # @return [Integer] HTTP status
    attr_reader :status
    # @return [String] machine-readable error code, +"unknown"+ when the answer carried none
    attr_reader :code
    # @return [String, nil] the service's id for the request
    attr_reader :request_id
    # @return [Integer, nil] how long to wait before asking again, in milliseconds
    attr_reader :retry_after_ms

    # @param message [String]
    # @param status [Integer] see {#status}
    # @param code [String] see {#code}
    # @param request_id [String, nil] see {#request_id}
    # @param retry_after_ms [Integer, nil] see {#retry_after_ms}
    def initialize(message, status:, code:, request_id: nil, retry_after_ms: nil)
      details = "status #{status}, code #{code}"
      details += ", request id #{request_id}" if request_id && !request_id.empty?
      super("#{message} (#{details})")
      @status = status
      @code = code
      @request_id = request_id
      @retry_after_ms = retry_after_ms
    end

    # @api private
    # @return [Class] the error class for an HTTP status and error code
    def self.class_for(status, code)
      case status
      when 400, 404, 405, 408, 413, 422 then BadRequestError
      when 401 then AuthenticationError
      when 402 then (code == "credits_exhausted") ? InsufficientCreditsError : LimitReachedError
      when 403 then (code == "target_blocked") ? TargetBlockedError : PermissionDeniedError
      when 429 then RateLimitError
      when 502 then (code == "target_unreached") ? TargetUnreachedError : ServerError
      else (status >= 500) ? ServerError : APIError
      end
    end
  end

  # The request was malformed or cannot be carried out (400, 404, 405, 408, 413, 422).
  class BadRequestError < APIError; end

  # The key is missing or unknown (401).
  class AuthenticationError < APIError; end

  # No credits are left (402 +credits_exhausted+).
  class InsufficientCreditsError < APIError; end

  # A cost or key limit is reached (402).
  class LimitReachedError < APIError; end

  # This key or account may not do this (403).
  class PermissionDeniedError < APIError; end

  # The target's domain is on DoubleCrawl's restricted list (403 +target_blocked+, from routers
  # before ADR 0076). Not fetched and not billed, unless the URL redirected to a restricted domain: then the fetch is billed and its
  # content withheld. Never retried.
  class TargetBlockedError < PermissionDeniedError; end

  # Too many requests (429 +concurrency_limit_reached+), or the target's domain is paced
  # (429 +target_rate_limited+, not billed).
  class RateLimitError < APIError; end

  # No route reached the target (502 +target_unreached+).
  class TargetUnreachedError < APIError; end

  # The service failed (5xx).
  class ServerError < APIError; end
end
