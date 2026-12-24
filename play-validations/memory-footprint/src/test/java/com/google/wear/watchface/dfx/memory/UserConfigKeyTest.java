package com.google.wear.watchface.dfx.memory;

import static org.junit.Assert.assertEquals;

import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

@RunWith(JUnit4.class)
public class UserConfigKeyTest {

    @Test
    public void buildConfigSet_noConfigurationKeys() {
        SizedIterator<UserConfigSet> configSetsIterator =
                UserConfigKey.buildConfigSets(Collections.emptyList());

        assertEquals(0, configSetsIterator.getSize());
        assertEquals(Collections.emptyList(), iteratorToList(configSetsIterator));
    }

    @Test
    public void buildConfigSet_createsAllConfigCombinations() throws Exception {
        Document document = DocumentBuilderFactory.newInstance().newDocumentBuilder().newDocument();
        List<UserConfigKey> testKeys = new LinkedList<>();
        testKeys.add(buildListConfigKey(document, "l1", "l1-1", "l1-2", "l1-3"));
        testKeys.add(buildListConfigKey(document, "l2", "l2-1", "l2-2", "l2-3"));
        testKeys.add(buildListConfigKey(document, "l3", "l3-1", "l3-2", "l3-3"));

        SizedIterator<UserConfigSet> configSetsIterator = UserConfigKey.buildConfigSets(testKeys);

        assertEquals(27, configSetsIterator.getSize());
    }

    @Test
    public void buildConfigSet_handlesEmptyConfigurations() throws Exception {
        Document document = DocumentBuilderFactory.newInstance().newDocumentBuilder().newDocument();
        List<UserConfigKey> testKeys = new LinkedList<>();
        testKeys.add(buildListConfigKey(document, "l1", "l1-1", "l1-2", "l1-3"));
        testKeys.add(buildListConfigKey(document, "l2"));
        testKeys.add(buildListConfigKey(document, "l3", "l3-1", "l3-2", "l3-3"));

        SizedIterator<UserConfigSet> configSetsIterator = UserConfigKey.buildConfigSets(testKeys);

        assertEquals(9, configSetsIterator.getSize());
    }

    @Test
    public void buildConfigSet_saturatesSizeOnOverflowAndDoesNotEagerlyAdvance() {
        Document document = XmlParsers.newDocument();
        List<UserConfigKey> testKeys = new LinkedList<>();
        // 2^64 overflows signed long if multiplied directly without saturation.
        for (int i = 0; i < 65; i++) {
            testKeys.add(buildListConfigKey(document, "l" + i, "a", "b"));
        }

        SizedIterator<UserConfigSet> configSetsIterator = UserConfigKey.buildConfigSets(testKeys);

        assertEquals(Long.MAX_VALUE, configSetsIterator.getSize());
        assertEquals(true, configSetsIterator.hasNext());
        UserConfigSet first = configSetsIterator.next();
        assertEquals(65, first.config.size());
    }

    @Test
    public void combine_doesNotInvokeTailIteratorNextUntilConsumed() {
        final int[] nextCalls = {0};
        SizedIterator<String> tail =
                new SizedIterator<String>() {
                    private boolean consumed = false;

                    @Override
                    public long getSize() {
                        return 1;
                    }

                    @Override
                    public boolean hasNext() {
                        return !consumed;
                    }

                    @Override
                    public String next() {
                        nextCalls[0]++;
                        consumed = true;
                        return "tail";
                    }
                };

        SizedIterator<String> combined =
                SizedIterator.combine(
                        tail, Collections.singletonList("head"), (t, u) -> t + "+" + u, u -> u);

        assertEquals(0, nextCalls[0]);
        assertEquals(1, combined.getSize());
        assertEquals("tail+head", combined.next());
        assertEquals(1, nextCalls[0]);
    }

    private <T> List<T> iteratorToList(Iterator<T> iterator) {
        return StreamSupport.stream(
                        Spliterators.spliteratorUnknownSize(iterator, Spliterator.ORDERED), false)
                .collect(Collectors.toList());
    }

    private static UserConfigKey buildListConfigKey(
            Document document, String listId, String... options) {
        Element node = document.createElement("ListConfiguration");
        for (String s : options) {
            Element listOption = document.createElement("ListOption");
            listOption.setAttribute("id", s);
            node.appendChild(listOption);
        }
        return new UserConfigKey(listId, node);
    }
}
