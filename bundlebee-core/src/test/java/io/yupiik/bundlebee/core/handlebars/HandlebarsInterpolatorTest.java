/*
 * Copyright (c) 2021 - present - Yupiik SAS - https://www.yupiik.com
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package io.yupiik.bundlebee.core.handlebars;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import io.yupiik.bundlebee.core.descriptor.Manifest;
import io.yupiik.bundlebee.core.service.AlveolusHandler;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class HandlebarsInterpolatorTest {

    private final HandlebarsInterpolator interpolator = new HandlebarsInterpolator(
            new Manifest.Alveolus(false, "test", null, List.of(), List.of(), false, List.of(), List.of(), Map.of()),
            new AlveolusHandler.LoadedDescriptor(
                    new Manifest.Descriptor("kubernetes", "test", null, null, false, false, List.of(), null, null),
                    null,
                    "yaml",
                    null,
                    null),
            null,
            Map.of(),
            (placeholder, id) -> {
                if ("{{payload}}".equals(placeholder)) {
                    // 2 bytes -> base64 ends with '=' padding, the char Fusion would HTML-escape
                    return "ab";
                }
                return null;
            });

    @Test
    void base64HelperKeepsPaddingLiteral() {
        final var result = interpolator.apply("{{base64 payload}}");
        // 2 bytes -> base64 has one '=' padding; it must stay a literal '=' (not &#x3D;)
        assertEquals("YWI=", result);
        assertFalse(result.contains("&#x3D;"), "base64 padding must not be HTML-escaped");
        assertEquals("ab", new String(Base64.getDecoder().decode(result), StandardCharsets.UTF_8));
    }

    @Test
    void base64UrlHelperIsNotEscaped() {
        final var result = interpolator.apply("{{base64url payload}}");
        assertEquals("YWI", result);
        assertEquals("ab", new String(Base64.getUrlDecoder().decode(result), StandardCharsets.UTF_8));
    }
}
