/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.wear.watchface.dfx.memory;

import static com.google.common.truth.Truth.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.w3c.dom.Document;

@RunWith(JUnit4.class)
public class DynamicNodePerConfigurationFootprintCalculatorTest {

    @Test
    public void greedyEvaluate_countsOldStyleDigitalClockPartTextResourcesInAmbient()
            throws Exception {
        String xml =
                "<WatchFace width=\"450\" height=\"450\"><UserConfigurations><BooleanConfiguration"
                        + " id=\"b1\" displayName=\"b1\" defaultValue=\"TRUE\""
                        + " /></UserConfigurations><BitmapFonts><BitmapFont name=\"bmf\"><Character"
                        + " name=\"0\" resource=\"glyph0\" width=\"10\" height=\"10\""
                        + " /></BitmapFont></BitmapFonts><Scene><BooleanConfiguration"
                        + " id=\"b1\"><BooleanOption id=\"TRUE\"><PartText x=\"0\" y=\"0\""
                        + " width=\"100\" height=\"100\"><Text><BitmapFont family=\"bmf\""
                        + " size=\"20\"><Template>%s<Parameter expression=\"[MINUTE]\""
                        + " /></Template></BitmapFont></Text></PartText>"
                        + "</BooleanOption></BooleanConfiguration></Scene></WatchFace>";
        Document doc = XmlParsers.parseDocument(xml.getBytes(StandardCharsets.UTF_8));

        Map<String, DrawableResourceDetails> resourceMap = new HashMap<>();
        resourceMap.put(
                "glyph0",
                DrawableResourceDetails.builder()
                        .setName("glyph0")
                        .setNumberOfImages(1)
                        .setBiggestFrameFootprintBytes(8192)
                        .setWidth(32)
                        .setHeight(64)
                        .setCanUseRGB565(false)
                        .build());

        // Force greedy evaluation (greedyEvaluationSwitch = 0 < 2 configs).
        EvaluationSettings settings = new EvaluationSettings("", /* greedyEvaluationSwitch= */ 0);
        long ambientBytes =
                new AmbientMemoryFootprintCalculator(doc, resourceMap, settings)
                        .computeAmbientMemoryFootprint(450, 450);

        assertThat(ambientBytes).isEqualTo(8192L);
    }

    @Test
    public void calculateMaxFootprintBytes_saturatesConfigCountSumAcrossIndependentComponents()
            throws Exception {
        // Two independent groups of 64 BooleanConfigurations each sharing one resource produce two
        // disjoint ResourceConfigTable components of size 2^64 (both saturating to Long.MAX_VALUE).
        // Without LongMath.saturatedAdd, their plain long sum wraps to -2L, bypassing
        // greedyEvaluate into lazyEvaluate under the default greedyEvaluationSwitch.
        StringBuilder xml = new StringBuilder();
        xml.append("<WatchFace width=\"450\" height=\"450\"><UserConfigurations>");
        for (int i = 0; i < 64; i++) {
            xml.append("<BooleanConfiguration id=\"a")
                    .append(i)
                    .append("\" displayName=\"a")
                    .append(i)
                    .append("\" defaultValue=\"TRUE\" />");
            xml.append("<BooleanConfiguration id=\"b")
                    .append(i)
                    .append("\" displayName=\"b")
                    .append(i)
                    .append("\" defaultValue=\"TRUE\" />");
        }
        xml.append("</UserConfigurations><Scene>");
        for (int i = 0; i < 64; i++) {
            xml.append("<BooleanConfiguration id=\"a")
                    .append(i)
                    .append("\"><BooleanOption id=\"TRUE\"><PartImage x=\"0\" y=\"0\"")
                    .append(" width=\"10\" height=\"10\"><Image resource=\"imgA\" /></PartImage>")
                    .append("</BooleanOption></BooleanConfiguration>");
            xml.append("<BooleanConfiguration id=\"b")
                    .append(i)
                    .append("\"><BooleanOption id=\"TRUE\"><PartImage x=\"0\" y=\"0\"")
                    .append(" width=\"10\" height=\"10\"><Image resource=\"imgB\" /></PartImage>")
                    .append("</BooleanOption></BooleanConfiguration>");
        }
        xml.append("</Scene></WatchFace>");
        Document doc = XmlParsers.parseDocument(xml.toString().getBytes(StandardCharsets.UTF_8));

        Map<String, DrawableResourceDetails> resourceMap = new HashMap<>();
        resourceMap.put(
                "imgA",
                DrawableResourceDetails.builder()
                        .setName("imgA")
                        .setNumberOfImages(1)
                        .setBiggestFrameFootprintBytes(100)
                        .setWidth(10)
                        .setHeight(10)
                        .setCanUseRGB565(false)
                        .build());
        resourceMap.put(
                "imgB",
                DrawableResourceDetails.builder()
                        .setName("imgB")
                        .setNumberOfImages(1)
                        .setBiggestFrameFootprintBytes(200)
                        .setWidth(10)
                        .setHeight(10)
                        .setCanUseRGB565(false)
                        .build());

        long activeBytes =
                new ActiveMemoryFootprintCalculator(doc, resourceMap, new EvaluationSettings(""))
                        .computeActiveMemoryFootprint();

        // greedyEvaluate counts each occurrence without cross-config dedup: 64 * 100 + 64 * 200.
        assertThat(activeBytes).isEqualTo(64L * 100L + 64L * 200L);
    }
}
