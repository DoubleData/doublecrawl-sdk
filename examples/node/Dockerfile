# Build context: the repository root.
#   docker build -f examples/node/Dockerfile -t doublecrawl-verify-node .
#   docker run --rm -e DOUBLECRAWL_API_KEY -e DOUBLECRAWL_BILLING_KEY doublecrawl-verify-node
FROM node:26-slim AS sdk
WORKDIR /sdk
COPY node/package.json node/package-lock.json ./
RUN npm ci
COPY node/tsconfig.json node/tsup.config.ts node/README.md node/LICENSE node/CHANGELOG.md ./
COPY node/src ./src
RUN mkdir /out && npm pack --pack-destination /out

FROM node:26-slim
WORKDIR /app
COPY --from=sdk /out/ /tmp/pkg/
RUN npm install --omit=dev /tmp/pkg/*.tgz && rm -r /tmp/pkg
COPY examples/node/check.mjs ./
USER node
ENTRYPOINT ["node", "check.mjs"]
