package dev.langchain4j.cdi.agenticai.tck;

import java.util.Collection;
import org.jboss.arquillian.junit5.IdentifiedTestException;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.TestExecutionExceptionHandler;
import org.opentest4j.TestAbortedException;

/**
 * Reports a test that was aborted inside the server as aborted, when the tests run in a server.
 *
 * <p>The TCK decides inside the container whether a test applies: outside it, it cannot tell whether an implementation
 * is present, and leaves every test enabled. A test that the run inside the server then disables comes back from
 * Arquillian as a failed result, an {@code IdentifiedTestException} that holds a {@code TestAbortedException}, which
 * the JUnit run of the client would report as an error.
 *
 * <p>This handler turns such a result, and only such a result, back into a {@code TestAbortedException}: an exception
 * that holds anything else than aborted tests is passed on as it is.
 */
public class ServerAbortedTests implements TestExecutionExceptionHandler {

    @Override
    public void handleTestExecutionException(ExtensionContext context, Throwable throwable) throws Throwable {
        if (throwable instanceof IdentifiedTestException identified) {
            Collection<Throwable> collected =
                    identified.getCollectedExceptions().values();
            if (!collected.isEmpty() && collected.stream().allMatch(TestAbortedException.class::isInstance)) {
                TestAbortedException aborted =
                        new TestAbortedException(collected.iterator().next().getMessage());
                aborted.addSuppressed(throwable);
                throw aborted;
            }
        }
        throw throwable;
    }
}
