package com.platform.bpm.flowable.el;

import com.platform.bpm.flowable.service.ObjectService;
import org.flowable.common.engine.api.variable.VariableContainer;
import org.flowable.common.engine.impl.javax.el.ELContext;
import org.flowable.common.engine.impl.javax.el.ELResolver;
import org.flowable.variable.api.delegate.VariableScope;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

/**
 * Flowable 8 ELResolver exposing the business object as read-only {@code ${obj}} inside
 * BPMN/CMMN expressions, gateways, and sentries. Backed by {@link ObjectService#loadProjection(String)}
 * and {@code TxObjectCache} so repeated expression evaluations incur zero redundant database queries.
 */
@Component
public class DynamicObjectELResolver extends ELResolver {

    public static final String ROOT_VAR = "obj";
    public static final String OBJECT_ID_VAR = "objectId";

    private final ObjectService objectService;

    public DynamicObjectELResolver(@Lazy ObjectService objectService) {
        this.objectService = objectService;
    }

    @Override
    public Object getValue(ELContext context, Object base, Object property) {
        if (base == null && ROOT_VAR.equals(property)) {
            VariableContainer container = (VariableContainer) context.getContext(VariableContainer.class);
            if (container == null) {
                container = (VariableContainer) context.getContext(VariableScope.class);
            }
            if (container != null && container.hasVariable(OBJECT_ID_VAR)) {
                Object rawId = container.getVariable(OBJECT_ID_VAR);
                if (rawId != null) {
                    context.setPropertyResolved(true);
                    return objectService.loadProjection(String.valueOf(rawId));
                }
            }
        }
        return null;
    }

    @Override
    public Class<?> getType(ELContext context, Object base, Object property) {
        if (base == null && ROOT_VAR.equals(property)) {
            context.setPropertyResolved(true);
            return Object.class;
        }
        return null;
    }

    @Override
    public boolean isReadOnly(ELContext context, Object base, Object property) {
        if (base == null && ROOT_VAR.equals(property)) {
            context.setPropertyResolved(true);
            return true;
        }
        return false;
    }

    @Override
    public void setValue(ELContext context, Object base, Object property, Object value) {
        if (base == null && ROOT_VAR.equals(property)) {
            context.setPropertyResolved(true);
            throw new UnsupportedOperationException(
                    "Business object 'obj' is read-only in expressions; use ObjectService.");
        }
    }

    @Override
    public Class<?> getCommonPropertyType(ELContext context, Object base) {
        return base == null ? String.class : Object.class;
    }
}
