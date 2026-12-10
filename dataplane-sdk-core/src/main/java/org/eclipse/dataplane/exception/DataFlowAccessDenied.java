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

package org.eclipse.dataplane.exception;

/**
 * Thrown when a control plane tries to operate on a data flow that belongs to another control plane.
 */
public class DataFlowAccessDenied extends Exception {

    public DataFlowAccessDenied(String controlplaneId, String dataFlowId) {
        super("Controlplane " + controlplaneId + " is not allowed to access data flow " + dataFlowId);
    }

}
