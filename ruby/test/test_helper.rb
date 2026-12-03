require "minitest/autorun"
require "webmock/minitest"
require "json"
require "zlib"
require "minitest/mock"
require "socket"
require "doublecrawl"

WebMock.disable_net_connect!(allow_localhost: true)
# Tests never ask DNS for the router nodes: the base host resolves to nothing, so calls go by hostname unless a
# test gives nodes.
DoubleCrawl::Nodes.singleton_class.prepend(Module.new do
  def lookup(_host)
    []
  end
end)

# The repository's shared test data. Outside the repository it is absent and the tests that read it skip.
CONTRACT = File.expand_path("../../contract", __dir__)
CONTRACT_ABSENT = "#{CONTRACT} is absent: run these tests from the repository"

module RouterStub
  ROUTER = "https://api.doublecrawl.com/request"
  KEY = "ddr_test_key_0123456789"
  TARGET = {"X-DD-Answered-By" => "target", "X-DD-Target-Outcome" => "delivered", "X-DD-Request-Id" => "r1"}.freeze

  # Stubs the router and records the request it receives in @sent.
  def stub_router(status: 200, headers: TARGET, body: "")
    stub_answers(:post, ROUTER, {status: status, headers: headers, body: body})
  end

  # Stubs +url+ to give +answers+ in turn, the last one from then on, and records each request in
  # @requests and the last one in @sent. An answer that is an exception class is raised instead;
  # one that responds to +call+ is called with the request.
  def stub_answers(method, url, *answers)
    @requests = []
    stub_request(method, url).to_return(*answers.map do |answer|
      lambda do |request|
        @requests << (@sent = request)
        raise answer if answer.is_a?(Class) && answer < Exception

        answer.respond_to?(:call) ? answer.call(request) : answer
      end
    end)
  end

  # Skips a test that needs the contract when it is absent; under CI that fails instead.
  def require_contract
    return if Dir.exist?(CONTRACT)

    ENV["CI"] ? flunk(CONTRACT_ABSENT) : skip(CONTRACT_ABSENT)
  end

  # @return [Object] the parsed JSON file at +path+ under the contract directory; skips when it is absent
  def contract(path)
    require_contract
    JSON.parse(File.read(File.join(CONTRACT, path)))
  end

  # @return [Hash] the recorded Billing API answer +name+, as a WebMock answer
  def fixture(name)
    data = contract("billing/#{name}.json")
    {status: data["status"], body: JSON.generate(data["body"]),
     headers: data["headers"].group_by(&:first).transform_values { |pairs| pairs.map(&:last) }}
  end

  def sent_json
    JSON.parse(@sent.body)
  end

  # Starts a real router on localhost that reads one request, then writes +answer+ chunk by chunk,
  # pausing +pause+ seconds before each. Returns its base URL.
  def local_router(*answer, pause: 0)
    server = TCPServer.new("127.0.0.1", 0)
    thread = Thread.new do
      socket = server.accept
      length = 0
      until (line = socket.gets) == "\r\n"
        length = line.split(":", 2).last.to_i if line.downcase.start_with?("content-length:")
      end
      socket.read(length)
      answer.each do |chunk|
        sleep pause
        socket.write(chunk)
      end
    rescue IOError, SystemCallError
      nil
    ensure
      socket&.close
    end
    (@servers ||= []) << [server, thread]
    "http://127.0.0.1:#{server.addr[1]}"
  end

  def teardown
    (@servers || []).each do |server, thread|
      thread.kill.join
      server.close
    end
    super
  end

  def client(**options)
    DoubleCrawl::Client.new(api_key: KEY, **options)
  end
end

# A clock for a client or its billing namespace: waiting advances it instead of sleeping.
class FakeClock
  attr_accessor :now
  attr_reader :waits

  def initialize
    @now = 1000.0
    @waits = []
  end

  # @return +target+, now reading and waiting on this clock
  def attach(target)
    clock = self
    target.define_singleton_method(:now) { clock.now }
    target.define_singleton_method(:wait) do |seconds|
      clock.waits << seconds
      clock.now += seconds
    end
    target
  end
end
