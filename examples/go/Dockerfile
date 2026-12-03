# Build context: the repository root.
#   docker build -f examples/go/Dockerfile -t doublecrawl-verify-go .
#   docker run --rm -e DOUBLECRAWL_API_KEY -e DOUBLECRAWL_BILLING_KEY doublecrawl-verify-go
FROM golang:1.27 AS build
WORKDIR /src
COPY go ./go
COPY examples/go ./examples/go
WORKDIR /src/examples/go
RUN CGO_ENABLED=0 go build -trimpath -o /check .

FROM gcr.io/distroless/static-debian12:nonroot
COPY --from=build /check /check
ENTRYPOINT ["/check"]
