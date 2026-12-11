package io.github.rmansoor.tray.registry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;
import java.util.List;
import org.junit.jupiter.api.Test;

class AddressRangeTest {

  private static InetAddress ip(String literal) throws Exception {
    return InetAddress.getByName(literal);
  }

  @Test
  void ipv4RangesMatchTheirAddressesOnly() throws Exception {
    AddressRange r = AddressRange.parse("10.20.0.0/16");
    assertThat(r.contains(ip("10.20.0.1"))).isTrue();
    assertThat(r.contains(ip("10.20.255.254"))).isTrue();
    assertThat(r.contains(ip("10.21.0.1"))).isFalse();
    assertThat(r.contains(ip("::ffff:10.20.0.1"))).as("IPv4-mapped literal is plain IPv4 in Java").isTrue();
    assertThat(AddressRange.parse("10.20.3.7/20").contains(ip("10.20.15.1"))).as("host bits are ignored").isTrue();
  }

  @Test
  void ipv6RangesAndSingleAddresses() throws Exception {
    assertThat(AddressRange.parse("fd00:20::/64").contains(ip("fd00:20::17"))).isTrue();
    assertThat(AddressRange.parse("fd00:20::/64").contains(ip("fd00:21::17"))).isFalse();
    assertThat(AddressRange.parse("fd00:20::/64").contains(ip("10.0.0.1"))).isFalse();
    assertThat(AddressRange.parse("10.0.4.17").contains(ip("10.0.4.17"))).isTrue();
    assertThat(AddressRange.parse("10.0.4.17").contains(ip("10.0.4.18"))).isFalse();
    assertThat(AddressRange.parse("0.0.0.0/0").contains(ip("203.0.113.9"))).isTrue();
  }

  @Test
  void onlyAddressLiteralsAreAcceptedSoParsingNeverLooksUpANAme() {
    for (String bad : List.of("", "workers.internal/24", "localhost", "10.0.0/8", "10.0.0.0/33", "10.0.0.0/x", "fd00::/129")) {
      assertThatThrownBy(() -> AddressRange.parse(bad)).as(bad).isInstanceOf(IllegalArgumentException.class);
    }
  }
}
