package com.ranikunlabs.platform.identity.contract;

/**
 * Skeleton for port contract tests shared by the JPA and DynamoDB adapters (design section 5, rule 4).
 *
 * <p>A concrete port contract (one per Port, for example registration) extends this class and supplies the
 * adapter under test. The JPA subclass runs against PostgreSQL through Testcontainers and the DynamoDB subclass
 * runs against DynamoDB Local. This skeleton defines only the hook and contains no test methods yet, so it runs
 * nothing by itself. Shared contract methods are added here when a port has both adapters.
 *
 * @param <P> the port implementation under test
 */
public abstract class IdentityPortContractTest<P> {

    /** Creates a fresh port backed by an empty store for one test. */
    protected abstract P createPort() throws Exception;

    /** Releases the store and client after one test. The default does nothing. */
    protected void release(P port) throws Exception {
    }
}
