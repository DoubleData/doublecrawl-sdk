# Build context: the repository root.
#   docker build -f examples/php/Dockerfile -t doublecrawl-verify-php .
#   docker run --rm -e DOUBLECRAWL_API_KEY -e DOUBLECRAWL_BILLING_KEY doublecrawl-verify-php
ARG PHP=8.6

FROM composer:2 AS deps
ARG PHP
COPY php/composer.json php/README.md php/CHANGELOG.md php/LICENSE /sdk/
COPY php/src /sdk/src
WORKDIR /app
COPY examples/php/composer.json ./
# Resolve for the runtime below, not for the PHP this composer image happens to run.
RUN composer config platform.php "$PHP" \
    && composer update --no-dev --no-interaction --no-progress --optimize-autoloader

# Debian-based -cli rather than alpine: glibc and the stock curl/OpenSSL build most PHP users deploy on.
FROM php:${PHP}-cli
WORKDIR /app
COPY --from=deps /app ./
COPY examples/php/check.php ./
USER www-data
ENTRYPOINT ["php", "check.php"]
