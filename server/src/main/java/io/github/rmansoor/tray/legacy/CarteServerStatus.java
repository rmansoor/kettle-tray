package io.github.rmansoor.tray.legacy;

import java.io.ByteArrayInputStream;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * The figures in Carte's {@code /kettle/status/?xml=Y} answer ({@code <serverstatus>}), as every PDI version since
 * 4.x writes it. Missing numbers are -1.
 */
public record CarteServerStatus(
    long memoryFree, long memoryTotal, int cpuCores, long cpuProcessNanos, long uptimeMs, int threadCount,
    double loadAverage, String os, int running) {

  /** The largest answer read; a busy Carte lists every run it remembers. */
  public static final int MAX_BYTES = 8 * 1024 * 1024;

  public static CarteServerStatus parse(byte[] xml) {
    Document doc;
    try {
      DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
      f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
      f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      f.setFeature("http://xml.org/sax/features/external-general-entities", false);
      f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
      f.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
      f.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
      f.setXIncludeAware(false);
      f.setExpandEntityReferences(false);
      DocumentBuilder b = f.newDocumentBuilder();
      b.setErrorHandler(null);
      doc = b.parse(new ByteArrayInputStream(xml));
    } catch (Exception e) {
      throw new IllegalArgumentException("not a Carte <serverstatus> document");
    }
    Element root = doc.getDocumentElement();
    if (!root.getTagName().equals("serverstatus")) {
      throw new IllegalArgumentException("not a Carte <serverstatus> document");
    }
    String os = String.join(" ", text(root, "os_name"), text(root, "os_version"), text(root, "os_arch")).trim();
    return new CarteServerStatus(num(root, "memory_free"), num(root, "memory_total"), (int) num(root, "cpu_cores"),
        num(root, "cpu_process_time"), num(root, "uptime"), (int) num(root, "thread_count"),
        dbl(root, "load_avg"), os.isEmpty() ? null : os, running(root, "transstatus") + running(root, "jobstatus"));
  }

  private static int running(Element root, String tag) {
    NodeList list = root.getElementsByTagName(tag);
    int n = 0;
    for (int i = 0; i < list.getLength(); i++) {
      String s = text((Element) list.item(i), "status_desc");
      if (s.startsWith("Running") || s.startsWith("Initializing") || s.startsWith("Paused")) {
        n++;
      }
    }
    return n;
  }

  private static String text(Element parent, String tag) {
    for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
      if (n instanceof Element e && e.getTagName().equals(tag)) {
        return e.getTextContent().trim();
      }
    }
    return "";
  }

  private static long num(Element parent, String tag) {
    try {
      return Long.parseLong(text(parent, tag));
    } catch (NumberFormatException e) {
      return -1;
    }
  }

  private static double dbl(Element parent, String tag) {
    try {
      return Double.parseDouble(text(parent, tag));
    } catch (NumberFormatException e) {
      return -1;
    }
  }
}
