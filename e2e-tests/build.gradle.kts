/*
 *  Copyright (c) 2026 Fraunhofer-Gesellschaft zur Förderung der angewandten Forschung e.V.
 *
 *  This program and the accompanying materials are made available under the
 *  terms of the Apache License, Version 2.0 which is available at
 *  https://www.apache.org/licenses/LICENSE-2.0
 *
 *  SPDX-License-Identifier: Apache-2.0
 *
 *  Contributors:
 *       Fraunhofer-Gesellschaft zur Förderung der angewandten Forschung e.V. - initial API and implementation
 *
 */

plugins {
    `java-library`
}

dependencies {
    testImplementation(project(":dataplane-sdk-core"))
    testImplementation(project(":dataplane-sdk-jakarta-ee"))
    testImplementation(project(":dataplane-sdk-oauth2-client-credentials"))
    testImplementation(project(":dataplane-sdk-oauth2-token-exchange"))

    testImplementation(libs.nimbus.jwt)

    testRuntimeOnly(libs.junit.launcher)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.assertJ)
    testImplementation(libs.awaitility)
    testImplementation(libs.jakarta.rsApi)
    testImplementation(libs.jersey.hk2)
    testImplementation(libs.jersey.jackson)
    testImplementation(libs.jersey.servlet)
    testImplementation(libs.jetty.ee10.servlet)
    testImplementation(libs.jetty.server)
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.parsson)
    testImplementation(libs.restAssured)
    testImplementation(libs.tck.dps)
    testImplementation(libs.wiremock.jetty12)
}

tasks.withType<PublishToMavenRepository>().configureEach {
    enabled = false
}

tasks.withType<PublishToMavenLocal>().configureEach {
    enabled = false
}
