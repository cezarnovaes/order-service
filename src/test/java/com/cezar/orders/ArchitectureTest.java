package com.cezar.orders;

import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

@AnalyzeClasses(packages = "com.cezar.orders", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

    @ArchTest
    static final ArchRule features_do_not_depend_on_each_other_in_circles =
            slices().matching("com.cezar.orders.(*)..").should().beFreeOfCycles();

    /** Reports are fed by events only; reaching into the order code would undo that separation. */
    @ArchTest
    static final ArchRule reporting_knows_orders_only_through_events =
            noClasses().that().resideInAPackage("..reporting..")
                    .should().dependOnClassesThat().resideInAnyPackage("..order..", "..outbox..", "..payment..");

    @ArchTest
    static final ArchRule nothing_depends_on_the_demo =
            noClasses().that().resideOutsideOfPackage("..demo..")
                    .should().dependOnClassesThat().resideInAPackage("..demo..");
}
