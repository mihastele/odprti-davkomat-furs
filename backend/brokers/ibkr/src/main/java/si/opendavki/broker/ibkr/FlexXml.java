package si.opendavki.broker.ibkr;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/** Reads the records of a Flex Query XML response with their line numbers. DTDs and external entities are refused. */
final class FlexXml {
    private static final int SECTION_DEPTH = 4;

    /**
     * @param section    the element below {@code FlexStatement} (e.g. {@code Trades})
     * @param element    the record element itself (e.g. {@code Trade})
     * @param statement  attributes of the enclosing {@code FlexStatement}
     */
    record Rec(int line, String section, String element, Map<String, String> statement, Map<String, String> attributes) {
        String get(String name) { return attributes.getOrDefault(name, "").trim(); }
        String account() {
            String a = get("accountId");
            return a.isEmpty() ? statement.getOrDefault("accountId", "unknown") : a;
        }
    }

    private FlexXml() {}

    static List<Rec> read(byte[] content) throws XMLStreamException {
        XMLInputFactory factory = XMLInputFactory.newDefaultFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        XMLStreamReader xml = factory.createXMLStreamReader(new ByteArrayInputStream(content));
        List<Rec> records = new ArrayList<>();
        Map<String, String> statement = Map.of();
        String section = "";
        int depth = 0;
        while (xml.hasNext()) {
            int event = xml.next();
            if (event == XMLStreamConstants.DTD) throw new XMLStreamException("a document type declaration is not allowed");
            if (event == XMLStreamConstants.END_ELEMENT) depth--;
            if (event != XMLStreamConstants.START_ELEMENT) continue;
            depth++;
            String name = xml.getLocalName();
            if (depth == 1 && !name.equals("FlexQueryResponse")) throw new XMLStreamException("not a Flex Query response: <" + name + ">");
            if (name.equals("FlexStatement")) {
                statement = attributes(xml);
            } else if (depth == SECTION_DEPTH) {
                section = name;
                if (xml.getAttributeCount() > 0) records.add(new Rec(xml.getLocation().getLineNumber(), section, name, statement, attributes(xml)));
            } else if (depth > SECTION_DEPTH) {
                records.add(new Rec(xml.getLocation().getLineNumber(), section, name, statement, attributes(xml)));
            }
        }
        return records;
    }

    private static Map<String, String> attributes(XMLStreamReader xml) {
        Map<String, String> out = new HashMap<>();
        for (int i = 0; i < xml.getAttributeCount(); i++) out.put(xml.getAttributeLocalName(i), xml.getAttributeValue(i));
        return out;
    }
}
