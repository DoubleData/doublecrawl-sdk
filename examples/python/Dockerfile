# Build context: the repository root.
#   docker build -f examples/python/Dockerfile -t doublecrawl-verify-python .
#   docker run --rm -e DOUBLECRAWL_API_KEY -e DOUBLECRAWL_BILLING_KEY doublecrawl-verify-python
FROM python:3.14-slim
COPY python/pyproject.toml python/README.md python/CHANGELOG.md python/LICENSE /sdk/
COPY python/src /sdk/src
RUN pip install --no-cache-dir --root-user-action=ignore --disable-pip-version-check /sdk \
    && rm -rf /sdk
WORKDIR /app
COPY examples/python/check.py ./
USER nobody
ENTRYPOINT ["python", "check.py"]
