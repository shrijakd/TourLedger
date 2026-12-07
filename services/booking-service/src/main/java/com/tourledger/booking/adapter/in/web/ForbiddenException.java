package com.tourledger.booking.adapter.in.web;

/** The caller is authenticated but may not do this (HTTP 403). */
class ForbiddenException extends RuntimeException {

    ForbiddenException(String message) {
        super(message);
    }
}
