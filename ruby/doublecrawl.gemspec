require_relative "lib/doublecrawl/version"

Gem::Specification.new do |spec|
  spec.name = "doublecrawl"
  spec.version = DoubleCrawl::VERSION
  spec.authors = ["DoubleData"]
  spec.summary = "Ruby client for the DoubleCrawl fetch and Billing APIs."
  spec.description = "Ruby client for the DoubleCrawl fetch and Billing APIs. Standard library only."
  spec.homepage = "https://github.com/doubledata/doublecrawl-sdk"
  spec.license = "MIT"
  spec.required_ruby_version = ">= 3.0"
  spec.files = Dir.chdir(__dir__) { Dir["lib/**/*.rb"] + %w[LICENSE README.md CHANGELOG.md] }
  spec.metadata = {
    "homepage_uri" => spec.homepage,
    "source_code_uri" => "https://github.com/doubledata/doublecrawl-sdk/tree/main/ruby",
    "changelog_uri" => "https://github.com/doubledata/doublecrawl-sdk/blob/main/ruby/CHANGELOG.md",
    "bug_tracker_uri" => "https://github.com/doubledata/doublecrawl-sdk/issues",
    "documentation_uri" => "https://rubydoc.info/gems/doublecrawl",
    "rubygems_mfa_required" => "true"
  }
end
