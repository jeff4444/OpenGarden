# The Play build also leaves out info logging, so nothing about the person's AirPods or garden
# (packets, addresses, what was sent) is written to the phone's log. Warnings and errors stay.
-assumenosideeffects class android.util.Log {
    public static int i(...);
}
