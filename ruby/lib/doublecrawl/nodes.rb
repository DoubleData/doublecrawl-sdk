# frozen_string_literal: true

require "json"
require "resolv"

module DoubleCrawl
  # @api private
  # The router nodes behind the base host: reading a +/nodes+ answer and DNS.
  module Nodes
    module_function

    STEADY_REFRESH = 30
    URGENT_REFRESH = 5
    ABSENCES_BEFORE_DROP = 3
    # Most entries of a +/nodes+ answer that are kept.
    MAX_NODES = 64
    # Seconds that bound every fetch connect (the TLS handshake included) and the DNS lookup of the router nodes.
    CONNECT_TIMEOUT = 5

    OCTET = "(25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9][0-9]|[0-9])"
    IPV4 = /\A#{OCTET}(\.#{OCTET}){3}\z/

    # @return [Boolean] whether +value+ is an IPv4 address in dotted-quad form, without leading zeros or whitespace
    def ipv4?(value)
      value.is_a?(String) && IPV4.match?(value)
    end

    # Reads a +/nodes+ answer, untrusted input: +{"nodes":[{"ip":"…"}, …]}+ with IPv4 entries only, duplicates
    # folded, at most 64.
    # @param headers [Hash{String => Array<String>}] lower-cased header name to values
    # @return [Array<String>, :not_served, nil] the nodes; +:not_served+ for the router's own 404; nil for
    #   anything else
    def read_answer(status, headers, body)
      return :not_served if status == 404 && headers["x-dd-answered-by"]&.first == "double-router"
      return unless status == 200

      parsed = JSON.parse(body.dup.force_encoding(Encoding::UTF_8))
      entries = parsed["nodes"] if parsed.is_a?(Hash)
      return unless entries.is_a?(Array)

      entries.filter_map { |entry| entry["ip"] if entry.is_a?(Hash) && ipv4?(entry["ip"]) }.uniq.first(MAX_NODES)
    rescue JSON::ParserError, EncodingError
      nil
    end

    # @return [Array<String>] the host's A records, asked of DNS within the connect timeout
    def lookup(host)
      Resolv::DNS.open do |dns|
        dns.timeouts = CONNECT_TIMEOUT
        dns.getresources(host, Resolv::DNS::Resource::IN::A).map { |record| record.address.to_s }.uniq
      end
    end
  end

  # @api private
  # The current nodes: new IPs join at once, a known IP leaves after 3 answers without it, and an answer never
  # empties the set. Not thread-safe: its {Route} guards it.
  class NodeSet
    attr_reader :ips
    attr_accessor :last_refresh, :not_served

    def initialize(ips)
      @ips = ips.uniq
      @absences = {}
      @last_refresh = nil
      @not_served = false
    end

    # Merges a non-empty answer; an empty one changes nothing.
    # @return [Boolean] whether the set changed
    def merge(answer)
      return false if answer.empty?

      merged = answer.uniq
      merged.each { |ip| @absences.delete(ip) }
      @ips.each do |ip|
        next if merged.include?(ip)

        missed = @absences.fetch(ip, 0) + 1
        if missed >= Nodes::ABSENCES_BEFORE_DROP
          @absences.delete(ip)
        else
          @absences[ip] = missed
          merged << ip
        end
      end
      changed = merged.sort != @ips.sort
      @ips = merged
      changed
    end

    # @return [Boolean] whether a refresh is due: every 30 s, every 5 s when +urgent+ (unless +/nodes+ is not
    #   served) or while the set is empty
    def due?(urgent, now)
      return true if @last_refresh.nil?

      # A router without /nodes gains nothing from being asked faster.
      fast = (urgent && !@not_served) || @ips.empty?
      now - @last_refresh >= (fast ? Nodes::URGENT_REFRESH : Nodes::STEADY_REFRESH)
    end
  end
end
