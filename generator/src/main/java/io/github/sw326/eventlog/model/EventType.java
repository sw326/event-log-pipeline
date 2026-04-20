package io.github.sw326.eventlog.model;

public enum EventType {
    PAGE_VIEW("page_view"),
    CLASS_VIEW("class_view"),
    PAYMENT_COMPLETED("payment_completed"),
    ERROR("error");

    private final String dbValue;

    EventType(String dbValue) {
        this.dbValue = dbValue;
    }

    public String dbValue() {
        return dbValue;
    }
}