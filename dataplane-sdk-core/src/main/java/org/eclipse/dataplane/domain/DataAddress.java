/*
 *  Copyright (c) 2025 Think-it GmbH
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

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

@JsonIgnoreProperties(value = {"@type"}, allowGetters = true)
public record DataAddress(
        String endpointType,
        String endpoint,
        List<EndpointProperty> endpointProperties
) {

    @JsonProperty("@type")
    public String getType() {
        return "DataAddress";
    }

    public record EndpointProperty(
            @JsonProperty("@type") String type,
            String name,
            String value
    ) {

        private static final String TYPE = "EndpointProperty";

        public EndpointProperty {
            if (type == null) {
                type = TYPE;
            }
        }
    }
}
