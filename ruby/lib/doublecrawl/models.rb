# frozen_string_literal: true

require "date"
require "time"

module DoubleCrawl
  # @api private
  # Conversions of Billing API values.
  module Models
    module_function

    # Credits are sent as strings so they stay exact past 2**53; counts are JSON integers. Either must be
    # an exact integer: 1.5 or "1e3" is refused rather than rounded.
    def integer(value)
      Integer(value.to_s, 10)
    end

    def time(value)
      value && Time.iso8601(value).getutc
    end

    def date(value)
      value && Date.iso8601(value)
    end

    def list(values, model)
      raise TypeError, "expected an array, got #{values.class}" unless values.is_a?(Array)

      values.map { |value| model.parse(object(value)) }.freeze
    end

    def object(value)
      raise TypeError, "expected an object, got #{value.class}" unless value.is_a?(Hash)

      value
    end
  end

  # A batch of credits granted together.
  #
  # @!attribute [r] id
  #   @return [String]
  # @!attribute [r] source
  #   @return [String] how the credits were granted
  # @!attribute [r] amount
  #   @return [Integer] credits granted
  # @!attribute [r] remaining
  #   @return [Integer] credits left
  # @!attribute [r] expires_at
  #   @return [Time, nil] when the lot expires, in UTC; nil if never
  # @!attribute [r] created_at
  #   @return [Time] in UTC
  Lot = Struct.new(:id, :source, :amount, :remaining, :expires_at, :created_at, keyword_init: true) do
    # @api private
    def self.parse(data)
      new(id: data["id"], source: data["source"], amount: Models.integer(data["amount"]),
        remaining: Models.integer(data["remaining"]), expires_at: Models.time(data["expiresAt"]),
        created_at: Models.time(data.fetch("createdAt"))).freeze
    end
  end

  # The account's credits.
  #
  # @!attribute [r] total
  #   @return [Integer] credits across every unexpired lot
  # @!attribute [r] lots
  #   @return [Array<Lot>]
  Balance = Struct.new(:total, :lots, keyword_init: true) do
    # @api private
    def self.parse(data)
      new(total: Models.integer(data["total"]), lots: Models.list(data.fetch("lots"), Lot)).freeze
    end
  end

  # Usage of one key or agent, and with +by_day+ of one UTC day.
  #
  # @!attribute [r] key_id
  #   @return [String, nil]
  # @!attribute [r] agent_id
  #   @return [String, nil]
  # @!attribute [r] name
  #   @return [String]
  # @!attribute [r] day
  #   @return [Date, nil] the UTC day; nil unless by day
  # @!attribute [r] requests
  #   @return [Integer]
  # @!attribute [r] credits
  #   @return [Integer]
  UsageItem = Struct.new(:key_id, :agent_id, :name, :day, :requests, :credits, keyword_init: true) do
    # @api private
    def self.parse(data)
      new(key_id: data["keyId"], agent_id: data["agentId"], name: data["name"], day: Models.date(data["day"]),
        requests: Models.integer(data["requests"]), credits: Models.integer(data["credits"])).freeze
    end
  end

  # Usage summed over every item.
  #
  # @!attribute [r] requests
  #   @return [Integer]
  # @!attribute [r] credits
  #   @return [Integer]
  UsageTotals = Struct.new(:requests, :credits, keyword_init: true) do
    # @api private
    def self.parse(data)
      new(requests: Models.integer(data["requests"]), credits: Models.integer(data["credits"])).freeze
    end
  end

  # Usage over a period of UTC days.
  #
  # @!attribute [r] from
  #   @return [Date] first day, inclusive
  # @!attribute [r] to
  #   @return [Date] day after the last, exclusive
  # @!attribute [r] by
  #   @return [String] +key+ or +day+
  # @!attribute [r] items
  #   @return [Array<UsageItem>]
  # @!attribute [r] totals
  #   @return [UsageTotals]
  Usage = Struct.new(:from, :to, :by, :items, :totals, keyword_init: true) do
    # @api private
    def self.parse(data)
      new(from: Models.date(data.fetch("from")), to: Models.date(data.fetch("to")), by: data["by"],
        items: Models.list(data.fetch("items"), UsageItem), totals: UsageTotals.parse(Models.object(data.fetch("totals")))).freeze
    end
  end

  # An invoice.
  #
  # @!attribute [r] id
  #   @return [String]
  # @!attribute [r] date
  #   @return [Time] in UTC
  # @!attribute [r] number
  #   @return [String, nil] nil for one not issued
  # @!attribute [r] description
  #   @return [String, nil]
  # @!attribute [r] amount_cents
  #   @return [Integer]
  # @!attribute [r] status
  #   @return [String]
  # @!attribute [r] pdf_url
  #   @return [String, nil]
  # @!attribute [r] hosted_url
  #   @return [String, nil]
  Invoice = Struct.new(:id, :date, :number, :description, :amount_cents, :status, :pdf_url, :hosted_url,
    keyword_init: true) do
    # @api private
    def self.parse(data)
      new(id: data["id"], date: Models.time(data.fetch("date")), number: data["number"],
        description: data["description"], amount_cents: Models.integer(data["amountCents"]), status: data["status"],
        pdf_url: data["pdfUrl"], hosted_url: data["hostedUrl"]).freeze
    end
  end

  # One page of invoices, newest first.
  #
  # @!attribute [r] items
  #   @return [Array<Invoice>]
  # @!attribute [r] next_cursor
  #   @return [String, nil] what {Billing#invoices} takes for the next page; nil on the last
  InvoicePage = Struct.new(:items, :next_cursor, keyword_init: true) do
    # @api private
    def self.parse(data)
      new(items: Models.list(data.fetch("items"), Invoice), next_cursor: data["nextCursor"]).freeze
    end
  end

  # A fetch API key; the key itself is never returned.
  #
  # @!attribute [r] id
  #   @return [String]
  # @!attribute [r] name
  #   @return [String]
  # @!attribute [r] owner
  #   @return [String, nil]
  # @!attribute [r] status
  #   @return [String]
  # @!attribute [r] created_at
  #   @return [Time] in UTC
  # @!attribute [r] last_used_at
  #   @return [Time, nil] in UTC
  Key = Struct.new(:id, :name, :owner, :status, :created_at, :last_used_at, keyword_init: true) do
    # @api private
    def self.parse(data)
      new(id: data["id"], name: data["name"], owner: data["owner"], status: data["status"],
        created_at: Models.time(data.fetch("createdAt")), last_used_at: Models.time(data["lastUsedAt"])).freeze
    end
  end

  # A coding agent connected to the account.
  #
  # @!attribute [r] id
  #   @return [String]
  # @!attribute [r] name
  #   @return [String]
  # @!attribute [r] client
  #   @return [String]
  # @!attribute [r] owner
  #   @return [String, nil]
  # @!attribute [r] status
  #   @return [String]
  # @!attribute [r] created_at
  #   @return [Time] in UTC
  # @!attribute [r] last_used_at
  #   @return [Time, nil] in UTC
  Agent = Struct.new(:id, :name, :client, :owner, :status, :created_at, :last_used_at, keyword_init: true) do
    # @api private
    def self.parse(data)
      new(id: data["id"], name: data["name"], client: data["client"], owner: data["owner"], status: data["status"],
        created_at: Models.time(data.fetch("createdAt")), last_used_at: Models.time(data["lastUsedAt"])).freeze
    end
  end
end
