FROM golang:1.26 AS builder
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY . .
RUN CGO_ENABLED=0 go build -o /out/sandbox ./cmd/sandbox

FROM debian:bookworm-slim
RUN apt-get update && apt-get install -y --no-install-recommends git ca-certificates \
    && rm -rf /var/lib/apt/lists/* \
    && mkdir -p /var/lib/codecraft
COPY --from=builder /out/sandbox /usr/local/bin/sandbox
WORKDIR /var/lib/codecraft
EXPOSE 9090
ENTRYPOINT ["/usr/local/bin/sandbox"]
