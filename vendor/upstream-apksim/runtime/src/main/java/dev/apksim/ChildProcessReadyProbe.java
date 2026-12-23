package dev.apksim;

/** Small test helper for the child-process readiness handshake; not used by production launches. */
public final class ChildProcessReadyProbe {
  private ChildProcessReadyProbe() {}

  public static void main(String[] args) {
    String processName = System.getProperty("apksim.processName", "unknown");
    String pkg = args.length == 0 ? "dev.apksim.probe" : args[0];
    System.out.println("APKSIM_CHILD_PROCESS_READY pid=" + ProcessHandle.current().pid()
        + " process=" + processName + " package=" + pkg + " application=probe");
    System.out.flush();
  }
}
