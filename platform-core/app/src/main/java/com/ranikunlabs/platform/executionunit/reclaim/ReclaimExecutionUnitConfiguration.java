package com.ranikunlabs.platform.executionunit.reclaim;

import com.ranikunlabs.platform.executionunit.common.ExecutionUnitProfileGuard;
import com.ranikunlabs.platform.executionunit.common.RequiresRuntimeProfile;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Reclaim-only execution unit configuration (profile {@code lambda-reclaim}). It imports no product module, so it has
 * no Identity, no Shared AI model provider, and no product HTTP mapping. Reclaim logic is not part of this change.
 *
 * <p>This class is not an execution entry point and has no main method. A later Lambda handler passes this class to
 * the container handler. Component scan is limited to this package, for the same reason as the Shared AI unit.
 */
@SpringBootApplication
@RequiresRuntimeProfile(ExecutionUnitProfileGuard.RECLAIM)
public class ReclaimExecutionUnitConfiguration {
}
