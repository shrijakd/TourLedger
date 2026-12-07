/**
 * Redis token-bucket rate limiting (ADR-0017): one bucket per authenticated customer (IP for anonymous calls), with
 * a tighter bucket for booking writes than for reads. Fails open: if Redis is unreachable requests are let through,
 * because the limiter protects capacity, it is not a security control.
 */
package com.tourledger.gateway.ratelimit;
