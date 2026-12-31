package io.opensharing.protocol;

import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ParameterContext;
import org.junit.jupiter.api.extension.ParameterResolutionException;
import org.junit.jupiter.api.extension.ParameterResolver;

final class ReferenceServerExtension implements ParameterResolver {
  @Override
  public boolean supportsParameter(ParameterContext parameter, ExtensionContext context) {
    return parameter.getParameter().getType() == ReferenceServer.class;
  }

  @Override
  public ReferenceServer resolveParameter(ParameterContext parameter, ExtensionContext context) {
    return context
        .getRoot()
        .getStore(ExtensionContext.Namespace.create(ReferenceServerExtension.class))
        .getOrComputeIfAbsent(
            ReferenceServer.class,
            key -> {
              try {
                return ReferenceServer.open();
              } catch (Exception e) {
                throw new ParameterResolutionException("Cannot initialize reference server.", e);
              }
            },
            ReferenceServer.class);
  }
}
