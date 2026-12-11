# Recording safety

Initial Android policy: warn at 20% phone battery, request graceful recording stop at 10%, warn at moderate Android thermal status and request stop at severe or higher. Unknown telemetry must be shown as unavailable, not as a healthy reading.

The policy is not yet wired into the application. Register lifecycle-scoped Android battery and thermal listeners, invoke the recording controller's graceful stop, suppress automatic restart until explicitly resumed, and preserve finalized segments. Glasses battery and temperature require separate supported Meta SDK telemetry; do not infer them from phone readings. Do not override device safety shutdowns.

Thresholds are initial conservative defaults, not measured hardware limits. Test on the actual phone and glasses. Audio drift correction and late packet handling remain outstanding.
