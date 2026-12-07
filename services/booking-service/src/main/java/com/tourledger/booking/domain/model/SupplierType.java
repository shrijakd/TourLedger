package com.tourledger.booking.domain.model;

/** The supplier categories a group tour is assembled from. Mirrors the Avro enum (minus its UNKNOWN default). */
public enum SupplierType {
    HOTEL,
    GUIDE,
    COACH,
    FLIGHT,
    TRAIN,
    RESTAURANT,
    ENTRANCE,
    TRANSFER,
    FERRY,
    ACTIVITY
}
