package com.willow;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

@AnalyzeClasses(packages = "com.willow", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

    @ArchTest
    static final ArchRule domainMustBePureJavaAndFrameworkFree =
            classes()
                    .that().resideInAPackage("..domain..")
                    .should().onlyDependOnClassesThat()
                    .resideInAnyPackage("java..", "com.willow.domain..");

    @ArchTest
    static final ArchRule domainMustNotDependOnForbiddenLibrariesOrOuterLayers =
            noClasses()
                    .that().resideInAPackage("..domain..")
                    .should().dependOnClassesThat()
                    .resideInAnyPackage(
                            "org.springframework..",
                            "jakarta.persistence..",
                            "org.sqlite..",
                            "java.net.http..",
                            "com.fasterxml.jackson.dataformat.yaml..",
                            "tools.jackson.dataformat.yaml..",
                            "com.anthropic..",
                            "com.openai..",
                            "org.gitlab4j..",
                            "com.atlassian..",
                            "..application..",
                            "..adapter.."
                    );

    @ArchTest
    static final ArchRule applicationMustNotDependOnAdaptersOrWeb =
            noClasses()
                    .that().resideInAPackage("..application..")
                    .should().dependOnClassesThat()
                    .resideInAnyPackage(
                            "..adapter..",
                            "org.springframework.web..",
                            "jakarta.persistence..",
                            "org.sqlite.."
                    )
                    .allowEmptyShould(true);

    @ArchTest
    static final ArchRule inboundAdaptersMustNotDependOnOutboundAdapters =
            noClasses()
                    .that().resideInAPackage("..adapter.in..")
                    .should().dependOnClassesThat()
                    .resideInAPackage("..adapter.out..")
                    .allowEmptyShould(true);

    @ArchTest
    static final ArchRule outboundAdaptersMustNotDependOnInboundAdapters =
            noClasses()
                    .that().resideInAPackage("..adapter.out..")
                    .should().dependOnClassesThat()
                    .resideInAPackage("..adapter.in..")
                    .allowEmptyShould(true);
}
