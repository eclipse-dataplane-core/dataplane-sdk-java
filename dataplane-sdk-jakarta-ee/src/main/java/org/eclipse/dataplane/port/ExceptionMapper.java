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
 *       Fraunhofer-Gesellschaft zur Förderung der angewandten Forschung e.V. - move Jakarta to separate module
 *
 */

package org.eclipse.dataplane.port;

import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.NotAuthorizedException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.WebApplicationException;
import org.eclipse.dataplane.exception.AuthorizationNotSupported;
import org.eclipse.dataplane.exception.ControlPlaneNotRegistered;
import org.eclipse.dataplane.exception.DataFlowAccessDenied;
import org.eclipse.dataplane.exception.ResourceNotFoundException;
import org.eclipse.dataplane.exception.UnauthorizedException;

import java.util.function.Function;

public interface ExceptionMapper {

    Function<Exception, WebApplicationException> MAP_TO_WSRS = exception -> {
        if (exception instanceof WebApplicationException webApplicationException) {
            return webApplicationException;
        }

        if (exception instanceof ResourceNotFoundException notFound) {
            return new NotFoundException(notFound);
        }

        if (exception instanceof ControlPlaneNotRegistered controlPlaneNotRegistered) {
            return new NotAuthorizedException(controlPlaneNotRegistered);
        }

        if (exception instanceof DataFlowAccessDenied accessDenied) {
            return new ForbiddenException(accessDenied);
        }

        if (exception instanceof AuthorizationNotSupported) {
            return new BadRequestException(exception);
        }

        if (exception instanceof UnauthorizedException unauthorized) {
            return new NotAuthorizedException(unauthorized);
        }

        return new WebApplicationException("unexpected internal server error");
    };

}
