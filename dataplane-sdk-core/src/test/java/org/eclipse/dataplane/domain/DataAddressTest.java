/*
 *  Copyright (c) 2026 Think-it GmbH
 *
 *  This program and the accompanying materials are made available under the
 *  terms of the Apache License, Version 2.0 which is available at
 *  https://www.apache.org/licenses/LICENSE-2.0
 *
 *  SPDX-License-Identifier: Apache-2.0
 *
 *  Contributors:
 *       Think-it GmbH - initial API and implementation
 *
 */

package org.eclipse.dataplane.domain;

import org.eclipse.dataplane.domain.DataAddress.EndpointProperty;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DataAddressTest {

    private final ObjectMapper objectMapper = JsonMapper.builder().build();

    @Test
    void shouldSerializeEndpointPropertyType() {
        var dataAddress = new DataAddress("http", "http://endpoint", List.of(new EndpointProperty("EndpointProperty", "name", "value")));

        var json = objectMapper.readTree(objectMapper.writeValueAsString(dataAddress));

        assertThat(json).isEqualTo(objectMapper.readTree("""
                {
                    "@type": "DataAddress",
                    "endpointType": "http",
                    "endpoint": "http://endpoint",
                    "endpointProperties": [ { "@type": "EndpointProperty", "name": "name", "value": "value" } ]
                }
                """));
    }

    @Test
    void shouldDeserializeEndpointPropertyType() {
        var property = objectMapper.readValue("""
                { "@type": "EndpointProperty", "name": "name", "value": "value" }
                """, EndpointProperty.class);

        assertThat(property).isEqualTo(new EndpointProperty("EndpointProperty", "name", "value"));
    }

    @Test
    void shouldSetDefaultEndpointPropertyType_whenNull() {
        var property = new EndpointProperty(null, "name", "value");

        assertThat(property.type()).isEqualTo("EndpointProperty");
    }

    @Test
    void shouldDeserializeEndpointProperty_whenStoredWithLegacyTypeField() {
        var property = objectMapper.readValue("""
                { "type": "EndpointProperty", "name": "name", "value": "value" }
                """, EndpointProperty.class);

        assertThat(property).isEqualTo(new EndpointProperty("EndpointProperty", "name", "value"));
    }
}
