package dev.apksim;

/** Small host-side entry point used to verify real child-JVM PID and process-name propagation. */
public final class ChildJvmProbe {
  private ChildJvmProbe() {}

  public static void main(String[] args) throws InterruptedException {
    System.out.println("pid=" + ProcessHandle.current().pid());
    System.out.println("processName=" + System.getProperty("apksim.processName", ""));
    System.out.println("child=" + System.getProperty("apksim.childProcess", "false"));
    System.out.flush();
    if (args.length > 0 && args[0].equals("sleep")) Thread.sleep(30_000);
  }
}
