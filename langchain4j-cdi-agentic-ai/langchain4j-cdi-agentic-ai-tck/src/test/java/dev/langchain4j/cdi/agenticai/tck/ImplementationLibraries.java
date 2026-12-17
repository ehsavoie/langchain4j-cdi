package dev.langchain4j.cdi.agenticai.tck;

import java.io.File;
import org.jboss.arquillian.container.test.spi.client.deployment.ApplicationArchiveProcessor;
import org.jboss.arquillian.core.spi.LoadableExtension;
import org.jboss.arquillian.test.spi.TestClass;
import org.jboss.shrinkwrap.api.Archive;
import org.jboss.shrinkwrap.api.spec.WebArchive;

/**
 * Adds the implementation to the archives of the TCK when they are deployed to a server: the Jakarta Agentic AI API,
 * langchain4j-cdi and LangChain4j, and AssertJ, which the tests use inside the server. They are the jars of the
 * directory named by the system property {@value #LIBRARIES_PROPERTY}, which the build fills with the dependencies of
 * scope {@code compile} of this module.
 *
 * <p>Without that property, as with an embedded container whose class path already has all of this, the archives are
 * left as the TCK makes them.
 */
public class ImplementationLibraries implements ApplicationArchiveProcessor, LoadableExtension {

    static final String LIBRARIES_PROPERTY = "langchain4j.cdi.agenticai.tck.libraries";

    @Override
    public void register(ExtensionBuilder builder) {
        builder.service(ApplicationArchiveProcessor.class, ImplementationLibraries.class);
    }

    @Override
    public void process(Archive<?> archive, TestClass testClass) {
        String directory = System.getProperty(LIBRARIES_PROPERTY);
        if (directory == null || directory.isBlank() || !(archive instanceof WebArchive webArchive)) {
            return;
        }
        File[] libraries = new File(directory).listFiles((dir, name) -> name.endsWith(".jar"));
        if (libraries == null || libraries.length == 0) {
            throw new IllegalStateException("No implementation library in " + directory
                    + ": the build is to copy them there before the tests run");
        }
        webArchive.addAsLibraries(libraries);
    }
}
