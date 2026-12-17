package dev.langchain4j.cdi.example.advisor;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.jboss.arquillian.container.test.api.Deployment;
import org.jboss.arquillian.container.test.api.RunAsClient;
import org.jboss.arquillian.junit5.ArquillianExtension;
import org.jboss.arquillian.test.api.ArquillianResource;
import org.jboss.shrinkwrap.api.ShrinkWrap;
import org.jboss.shrinkwrap.api.importer.ZipImporter;
import org.jboss.shrinkwrap.api.spec.WebArchive;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Deploys the application on the WildFly server the build provisioned and asks the agent for advice. The tests need no
 * Ollama: the application is deployed with {@link CannedModel}.
 */
@ExtendWith(ArquillianExtension.class)
@RunAsClient
class RentalAdvisorIT {

    /** The application as the build packaged it, with the model of the tests added. */
    @Deployment(testable = false)
    static WebArchive application() {
        return ShrinkWrap.create(ZipImporter.class, "rental-advisor-test.war")
                .importFrom(new File("target/ROOT.war"))
                .as(WebArchive.class)
                .addClass(CannedModel.class);
    }

    @ArquillianResource
    URL application;

    /** The root of the test deployment; the application itself is at the root of the server. */
    private URI advice(String path) throws URISyntaxException {
        return application.toURI().resolve(path);
    }

    private static HttpResponse<String> ask(URI advice, String need) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(advice)
                .header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString(need))
                .build();
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }

    @Test
    void anInquiryRunsTheWorkflowAndGetsItsAdvice() throws Exception {
        HttpResponse<String> response = ask(advice("advice"), "a week in the mountains with two kids");

        // Only the model of the tests answers this
        assertEquals(200, response.statusCode());
        assertEquals("A family car, for a week in the mountains with two kids", response.body());
    }

    @Test
    void theDecisionStopsTheWorkflowOfAnEmptyInquiry() throws Exception {
        HttpResponse<String> response = ask(advice("advice"), "   ");

        assertEquals(400, response.statusCode());
        assertEquals("Tell us in a few words what you need the car for.", response.body());
    }

    /** The application as it is shipped, at the root of the server: an empty inquiry stops before the model. */
    @Test
    void theShippedApplicationIsDeployedToo() throws Exception {
        HttpResponse<String> response = ask(advice("/advice"), "   ");

        assertEquals(400, response.statusCode());
        assertEquals("Tell us in a few words what you need the car for.", response.body());
    }
}
