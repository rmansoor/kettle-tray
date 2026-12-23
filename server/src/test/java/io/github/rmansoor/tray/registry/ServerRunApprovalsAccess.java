package io.github.rmansoor.tray.registry;

/** For tests outside this package. */
public final class ServerRunApprovalsAccess {

  private ServerRunApprovalsAccess() {}

  public static boolean loopbackAddress(String url) {
    return ServerRunApprovals.loopbackAddress(url);
  }
}
