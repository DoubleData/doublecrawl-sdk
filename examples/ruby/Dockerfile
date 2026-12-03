# Build context: the repository root.
#   docker build -f examples/ruby/Dockerfile -t doublecrawl-verify-ruby .
#   docker run --rm -e DOUBLECRAWL_API_KEY -e DOUBLECRAWL_BILLING_KEY doublecrawl-verify-ruby
FROM ruby:4.0-slim
COPY ruby/doublecrawl.gemspec ruby/LICENSE ruby/README.md ruby/CHANGELOG.md /sdk/
COPY ruby/lib /sdk/lib
RUN cd /sdk \
    && gem build doublecrawl.gemspec \
    && gem install --local --no-document doublecrawl-*.gem \
    && rm -rf /sdk
WORKDIR /app
COPY examples/ruby/check.rb ./
USER nobody
ENTRYPOINT ["ruby", "check.rb"]
