package com.ranikunlabs.platform.executionunit.sharedai;

import com.ranikunlabs.platform.executionunit.common.ExecutionUnitProfileGuard;
import com.ranikunlabs.platform.executionunit.common.RequiresRuntimeProfile;
import com.ranikunlabs.platform.sharedai.SharedAiModuleConfiguration;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Import;

/**
 * Shared AI-only execution unit configuration (profile {@code lambda-shared-ai}). It imports only the Shared AI module
 * and does not import Identity.
 *
 * <p>This class is not an execution entry point and has no main method. The service artifact keeps the single main in
 * {@code PlatformCoreApplication}. A later Lambda handler passes this class to the container handler, the same way
 * {@code StreamLambdaHandler} passes {@code PlatformCoreApplication}.
 *
 * <p>Component scan is limited to this package. It must not move up to {@code com.ranikunlabs.platform.core},
 * because {@code PlatformCoreApplication} scans that package and would then pull this configuration in.
 */
@SpringBootApplication
@RequiresRuntimeProfile(ExecutionUnitProfileGuard.SHARED_AI)
@Import(SharedAiModuleConfiguration.class)
public class SharedAiExecutionUnitConfiguration {
}
