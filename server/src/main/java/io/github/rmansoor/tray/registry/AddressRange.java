package io.github.rmansoor.tray.registry;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;

/**
 * An IPv4 or IPv6 address range in CIDR form ({@code 10.20.0.0/16}, {@code fd00::/8}), or a single address. Only
 * literal addresses are accepted, never host names, so parsing never touches DNS.
 */
public final class AddressRange {

  private final byte[] network;
  private final int prefix;
  private final String text;

  private AddressRange(byte[] network, int prefix, String text) {
    this.network = network;
    this.prefix = prefix;
    this.text = text;
  }

  /** Parses {@code a.b.c.d/n}, {@code ipv6/n} or a bare address (a /32 or /128). */
  public static AddressRange parse(String cidr) {
    String s = cidr == null ? "" : cidr.trim();
    int slash = s.indexOf('/');
    String addr = slash < 0 ? s : s.substring(0, slash);
    if (addr.isEmpty() || !isLiteral(addr)) {
      throw new IllegalArgumentException("not an IP address range: '" + cidr + "'");
    }
    byte[] bytes;
    try {
      bytes = InetAddress.getByName(addr).getAddress(); // a literal: no lookup
    } catch (UnknownHostException e) {
      throw new IllegalArgumentException("not an IP address range: '" + cidr + "'", e);
    }
    int bits = bytes.length * 8;
    int prefix;
    try {
      prefix = slash < 0 ? bits : Integer.parseInt(s.substring(slash + 1));
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("bad prefix length in '" + cidr + "'", e);
    }
    if (prefix < 0 || prefix > bits) {
      throw new IllegalArgumentException("prefix length must be 0-" + bits + " in '" + cidr + "'");
    }
    return new AddressRange(mask(bytes, prefix), prefix, s);
  }

  /** Whether the address falls in this range. An IPv4 address never matches an IPv6 range, and the reverse. */
  public boolean contains(InetAddress address) {
    byte[] a = address.getAddress();
    return a.length == network.length && Arrays.equals(mask(a, prefix), network);
  }

  /** Whether every address in this range is a loopback address (inside 127.0.0.0/8, or ::1/128). */
  public boolean isLoopbackOnly() {
    if (network.length == 4) {
      return prefix >= 8 && (network[0] & 0xff) == 127;
    }
    try {
      return prefix == 128 && InetAddress.getByAddress(network).isLoopbackAddress();
    } catch (UnknownHostException e) {
      return false;
    }
  }

  @Override
  public String toString() {
    return text;
  }

  private static byte[] mask(byte[] address, int prefix) {
    byte[] out = address.clone();
    for (int i = 0; i < out.length; i++) {
      int keep = Math.max(0, Math.min(8, prefix - i * 8));
      out[i] &= (byte) (0xFF << (8 - keep));
    }
    return out;
  }

  /** Digits and dots, or hex digits and colons: an address literal, so InetAddress won't do a name lookup. */
  private static boolean isLiteral(String s) {
    return s.matches("[0-9.]+") && s.chars().filter(c -> c == '.').count() == 3 || s.contains(":") && s.matches("[0-9a-fA-F:.]+");
  }
}
