package com.autovoice.server.contracts;

import static com.autovoice.server.contracts.DialogueJson.*;

/** Immutable input-start snapshot; never substitute a later session revision. */
public record BusinessContext(String businessTaskId,long businessRevision,String expectationId) {
    public BusinessContext { id(businessTaskId);integer(businessRevision);id(expectationId); }
    public static BusinessContext parse(Object value) {
        var n=node(value);fields(n,"businessTaskId","businessRevision","expectationId");
        return new BusinessContext(id(n,"businessTaskId"),integer(n,"businessRevision"),id(n,"expectationId"));
    }
}
