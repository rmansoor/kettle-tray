package io.github.rmansoor.tray.legacy;

import java.io.ByteArrayInputStream;
import java.util.Locale;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

/**
 * What an old Carte says about itself when it registers with a master: the {@code <slaveserver>} inside
 * {@code <SlaveServerDetection>}. Only the address is kept; the Carte account (user name and its reversibly
 * "encrypted" password) is read past and never stored.
 */
public record SlaveServerDetection(String name, String hostname, int port, String webAppName, boolean ssl) {

  /** The largest body accepted; a real detection is well under 2 KB. */
  public static final int MAX_BYTES = 64 * 1024;

  /** Parses the XML with DTDs, external entities and XInclude off. Throws IllegalArgumentException when unusable. */
  public static SlaveServerDetection parse(byte[] xml) {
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
      f.setNamespaceAware(false);
      DocumentBuilder b = f.newDocumentBuilder();
      b.setErrorHandler(null);
      doc = b.parse(new ByteArrayInputStream(xml));
    } catch (Exception e) {
      throw new IllegalArgumentException("not a SlaveServerDetection XML document");
    }
    Element root = doc.getDocumentElement();
    Element slave = root.getTagName().equals("slaveserver") ? root : child(root, "slaveserver");
    if (slave == null) {
      throw new IllegalArgumentException("no <slaveserver> element");
    }
    String hostname = text(slave, "hostname");
    String portText = text(slave, "port");
    if (hostname.isEmpty() || portText.isEmpty()) {
      throw new IllegalArgumentException("<slaveserver> needs a hostname and a port");
    }
    int port;
    try {
      port = Integer.parseInt(portText);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("port is not a number");
    }
    if (port < 1 || port > 65535) {
      throw new IllegalArgumentException("port is out of range");
    }
    String name = text(slave, "name");
    return new SlaveServerDetection(name.isEmpty() ? hostname + ":" + port : name, hostname, port,
        text(slave, "webAppName"), text(slave, "sslMode").equalsIgnoreCase("Y"));
  }

  /** {@code http(s)://hostname:port[/webAppName]}, the address Carte serves on. */
  public String advertisedUrl() {
    String app = webAppName.replaceAll("^/+|/+$", "");
    return (ssl ? "https" : "http") + "://" + hostname + ":" + port + (app.isEmpty() ? "" : "/" + app);
  }

  /** A stable worker id from the address, e.g. {@code legacy-etl-box-8081}; old Cartes don't have one. */
  public String workerId() {
    String raw = ("legacy-" + hostname + "-" + port).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]", "-");
    return raw.length() > 128 ? raw.substring(0, 128) : raw;
  }

  private static Element child(Element parent, String tag) {
    for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
      if (n instanceof Element e && e.getTagName().equals(tag)) {
        return e;
      }
    }
    return null;
  }

  private static String text(Element parent, String tag) {
    Element e = child(parent, tag);
    return e == null ? "" : e.getTextContent().trim();
  }
}
