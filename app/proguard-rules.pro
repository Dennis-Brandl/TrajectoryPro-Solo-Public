# Mission Solo release keep rules (Plan 9). Each rule names the failure it fixes; see tools/release-smoke.sh.
#
# None needed as of 1.0.0: tools/release-smoke.sh passes with the libraries' own consumer rules (kotlinx.serialization,
# Room, androidx.javascriptengine; quickjs-kt ships keep rules for its JNI classes in its AAR). Add a rule here only
# for a failure the smoke run shows, with a line naming that failure.
