/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.resource.template;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkiverse.mcp.server.CacheScope;
import io.quarkiverse.mcp.server.ResourceTemplate;
import io.streamshub.mcp.strimzi.resource.ResourceJson;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Build-time enforcement test: resource templates bypass the tool guardrails, so every class with a
 * {@code @ResourceTemplate} method must serialize through {@link ResourceJson} (which redacts) and must
 * not let clients share cached responses ({@link CacheScope#PRIVATE}).
 */
class ResourceTemplateEnforcementTest {

    private static final String STRIMZI_PACKAGE = "io.streamshub.mcp.strimzi";
    private static final int EXPECTED_TEMPLATE_COUNT = 6;

    ResourceTemplateEnforcementTest() {
    }

    @Test
    @DisplayName("Every resource template serializes through ResourceJson and is cached privately")
    void testResourceTemplatesAllClassesUseResourceJsonAndPrivateCache() throws Exception {
        List<Method> templates = discoverTemplateMethods();

        assertEquals(EXPECTED_TEMPLATE_COUNT, templates.size(),
            "Unexpected number of @ResourceTemplate methods; update EXPECTED_TEMPLATE_COUNT when adding one");
        for (Method method : templates) {
            Class<?> owner = method.getDeclaringClass();
            List<Class<?>> fieldTypes = new ArrayList<>();
            for (Field field : owner.getDeclaredFields()) {
                fieldTypes.add(field.getType());
            }
            assertTrue(fieldTypes.contains(ResourceJson.class),
                owner.getSimpleName() + " must serialize its resource through ResourceJson");
            assertFalse(fieldTypes.contains(ObjectMapper.class),
                owner.getSimpleName() + " must not serialize with ObjectMapper directly (no redaction)");
            ResourceTemplate annotation = method.getAnnotation(ResourceTemplate.class);
            assertEquals(CacheScope.PRIVATE, annotation.cacheControl().cacheScope(),
                owner.getSimpleName() + "." + method.getName() + " must use CacheScope.PRIVATE");
        }
    }

    private List<Method> discoverTemplateMethods() throws Exception {
        Path classesRoot = Paths.get(ResourceJson.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path packageRoot = classesRoot.resolve(STRIMZI_PACKAGE.replace('.', '/'));
        List<Method> methods = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(packageRoot)) {
            for (Path file : walk.filter(path -> path.toString().endsWith(".class")).toList()) {
                String relative = classesRoot.relativize(file).toString();
                if (relative.contains("$")) {
                    continue;
                }
                String className = relative.substring(0, relative.length() - ".class".length())
                    .replace(file.getFileSystem().getSeparator(), ".");
                for (Method method : Class.forName(className).getDeclaredMethods()) {
                    if (method.isAnnotationPresent(ResourceTemplate.class)) {
                        methods.add(method);
                    }
                }
            }
        }
        return methods;
    }
}
