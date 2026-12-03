package com.doublecrawl.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/** One invoice. Immutable. */
public final class Invoice {
    private final String id;
    private final Instant date;
    private final String number;
    private final String description;
    private final long amountCents;
    private final String status;
    private final String pdfUrl;
    private final String hostedUrl;

    @JsonCreator
    private Invoice(
            @JsonProperty(value = "id", required = true) String id,
            @JsonProperty(value = "date", required = true) Instant date,
            @JsonProperty(value = "number", required = true) String number,
            @JsonProperty(value = "description", required = true) String description,
            @JsonProperty(value = "amountCents", required = true) long amountCents,
            @JsonProperty(value = "status", required = true) String status,
            @JsonProperty(value = "pdfUrl", required = true) String pdfUrl,
            @JsonProperty(value = "hostedUrl", required = true) String hostedUrl) {
        this.id = id;
        this.date = date;
        this.number = number;
        this.description = description;
        this.amountCents = amountCents;
        this.status = status;
        this.pdfUrl = pdfUrl;
        this.hostedUrl = hostedUrl;
    }

    /**
     * @return the invoice's id
     */
    public String id() {
        return id;
    }

    /**
     * @return when the invoice was issued
     */
    public Instant date() {
        return date;
    }

    /**
     * @return the invoice number, once one is assigned
     */
    public Optional<String> number() {
        return Optional.ofNullable(number);
    }

    /**
     * @return what was bought
     */
    public Optional<String> description() {
        return Optional.ofNullable(description);
    }

    /**
     * @return the amount in cents
     */
    public long amountCents() {
        return amountCents;
    }

    /**
     * @return {@code "paid"}, {@code "partially_refunded"}, {@code "refunded"}, {@code "open"},
     *     {@code "void"} or {@code "uncollectible"}
     */
    public String status() {
        return status;
    }

    /**
     * @return where to download the PDF
     */
    public Optional<String> pdfUrl() {
        return Optional.ofNullable(pdfUrl);
    }

    /**
     * @return where to view the invoice online
     */
    public Optional<String> hostedUrl() {
        return Optional.ofNullable(hostedUrl);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof Invoice)) {
            return false;
        }
        Invoice other = (Invoice) o;
        return Objects.equals(id, other.id)
                && Objects.equals(date, other.date)
                && Objects.equals(number, other.number)
                && Objects.equals(description, other.description)
                && amountCents == other.amountCents
                && Objects.equals(status, other.status)
                && Objects.equals(pdfUrl, other.pdfUrl)
                && Objects.equals(hostedUrl, other.hostedUrl);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, date, number, description, amountCents, status, pdfUrl, hostedUrl);
    }

    /** Leaves out the invoice links: anyone holding one can open the invoice. */
    @Override
    public String toString() {
        return "Invoice{id="
                + id
                + ", date="
                + date
                + ", number="
                + number
                + ", description="
                + description
                + ", amountCents="
                + amountCents
                + ", status="
                + status
                + "}";
    }
}
