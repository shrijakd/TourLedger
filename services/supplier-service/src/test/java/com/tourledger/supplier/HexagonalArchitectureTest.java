package com.tourledger.supplier;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

@AnalyzeClasses(packages = "com.tourledger.supplier", importOptions = ImportOption.DoNotIncludeTests.class)
class HexagonalArchitectureTest {

    @ArchTest
    static final ArchRule domainIsFrameworkFree = noClasses()
            .that().resideInAPackage("..supplier.domain..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "org.springframework..", "jakarta..", "java.sql..", "com.fasterxml.jackson..",
                    "..supplier.application..", "..supplier.adapter..");

    @ArchTest
    static final ArchRule applicationDoesNotKnowAdapters = noClasses()
            .that().resideInAPackage("..supplier.application..")
            .should().dependOnClassesThat().resideInAPackage("..supplier.adapter..");

    @ArchTest
    static final ArchRule inboundAndOutboundAdaptersAreIndependent = noClasses()
            .that().resideInAPackage("..supplier.adapter.in..")
            .should().dependOnClassesThat().resideInAPackage("..supplier.adapter.out..");
}
