package com.tourledger.booking;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * Enforces the hexagonal (ports &amp; adapters) dependency rule at build time:
 * adapters → application → domain, never the other way round. See ADR-0005.
 */
@AnalyzeClasses(packages = "com.tourledger.booking", importOptions = ImportOption.DoNotIncludeTests.class)
class HexagonalArchitectureTest {

    @ArchTest
    static final ArchRule domainIsFrameworkFree = noClasses()
            .that().resideInAPackage("..booking.domain..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "org.springframework..", "jakarta.persistence..", "org.hibernate..",
                    "org.apache.kafka..", "org.apache.avro..", "com.fasterxml.jackson..",
                    "com.tourledger.events..", "com.tourledger.commands..",
                    "io.micrometer..", "io.opentelemetry..", "com.tourledger.observability..")
            .because("the domain model must be testable and evolvable without any infrastructure");

    @ArchTest
    static final ArchRule domainDoesNotKnowOuterLayers = noClasses()
            .that().resideInAPackage("..booking.domain..")
            .should().dependOnClassesThat().resideInAnyPackage("..booking.application..", "..booking.adapter..");

    @ArchTest
    static final ArchRule applicationDoesNotKnowAdapters = noClasses()
            .that().resideInAPackage("..booking.application..")
            .should().dependOnClassesThat().resideInAPackage("..booking.adapter..")
            .allowEmptyShould(true);

    @ArchTest
    static final ArchRule inboundAndOutboundAdaptersAreIndependent = noClasses()
            .that().resideInAPackage("..booking.adapter.in..")
            .should().dependOnClassesThat().resideInAPackage("..booking.adapter.out..")
            .allowEmptyShould(true)
            .because("inbound adapters talk to use-case ports, never directly to outbound adapters");
}
