/*
 *  Licensed to the Apache Software Foundation (ASF) under one or more
 *  contributor license agreements.  See the NOTICE file distributed with
 *  this work for additional information regarding copyright ownership.
 *  The ASF licenses this file to You under the Apache License, Version 2.0
 *  (the "License"); you may not use this file except in compliance with
 *  the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package org.apache.catalina.connector;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.servlet.MultipartConfigElement;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.Part;

import org.junit.Assert;
import org.junit.Test;

import org.apache.catalina.Context;
import org.apache.catalina.Wrapper;
import org.apache.catalina.startup.Tomcat;
import org.apache.catalina.startup.TomcatBaseTest;
import org.apache.tomcat.util.buf.ByteChunk;

/**
 * Tests the size tracking performed for multipart requests.
 * <p>
 * The equivalent size of every non-file part used to be accumulated in a 32-bit
 * counter. Since the size of a part is a 64-bit value, a sufficiently large
 * upload made that counter wrap around to a negative value which then silently
 * passed the <code>maxPostSize</code> check, so the limit could be bypassed.
 * Parts were also published to the application before their size had been
 * validated, which exposed the over sized part even when the limit was
 * enforced.
 */
public class TestRequestPostSizeOverflow extends TomcatBaseTest {

    private static final String CRLF = "\r\n";

    private static final String BOUNDARY = "TomcatMultipartBoundary";

    /**
     * A part that on its own exceeds maxPostSize must not be published to the
     * application.
     */
    @Test
    public void testOverSizedPartIsNotExposed() throws Exception {
        // The equivalent size of the part is 2 (name) + 1 + 64 (value) + 1
        String body = doMultipartRequest(30, new int[] { 64 });

        Assert.assertTrue(body, body.contains("getParts=IllegalStateException"));
        Assert.assertEquals(body, "published=0", getPublished(body));
    }

    /**
     * The part that exceeds the limit must not be published even where an
     * earlier part was within maxPostSize. Since a failed multi-part request is
     * now cleaned up as soon as the failure is known, the earlier part is not
     * left on the request either.
     */
    @Test
    public void testNoPartsAreExposedWhenALaterPartExceedsTheLimit() throws Exception {
        // The equivalent sizes are 2 + 1 + 4 + 1 == 8 and 2 + 1 + 64 + 1 == 68
        String body = doMultipartRequest(30, new int[] { 4, 64 });

        Assert.assertTrue(body, body.contains("getParts=IllegalStateException"));
        Assert.assertEquals(body, "published=0", getPublished(body));
    }

    /**
     * Parts within maxPostSize must still be visible to the application once
     * they have been validated.
     */
    @Test
    public void testPartsWithinTheLimitAreExposed() throws Exception {
        String body = doMultipartRequest(1000, new int[] { 4, 8 });

        Assert.assertTrue(body, body.contains("getParts=2"));
        Assert.assertEquals(body, "published=2", getPublished(body));
    }

    private String doMultipartRequest(int maxPostSize, int[] valueLengths) throws Exception {
        Tomcat tomcat = getTomcatInstance();

        Context ctx = tomcat.addContext("", TEMP_DIR);
        Wrapper w = Tomcat.addServlet(ctx, "parts", new PartsServlet());
        // No FileUpload level limits so that it is the connector's maxPostSize
        // that trips. The threshold keeps the parts in memory.
        w.setMultipartConfigElement(new MultipartConfigElement("", -1, -1, 1024 * 1024));
        ctx.addServletMappingDecoded("/parts", "parts");

        tomcat.getConnector().setMaxPostSize(maxPostSize);
        tomcat.start();

        Map<String,List<String>> reqHead = new HashMap<>();
        reqHead.put("Content-Type",
                Collections.singletonList("multipart/form-data; boundary=" + BOUNDARY));

        ByteChunk out = new ByteChunk();
        int rc = postUrl(buildBody(valueLengths), "http://localhost:" + getPort() + "/parts", out,
                reqHead, null);

        Assert.assertEquals(HttpServletResponse.SC_OK, rc);

        return out.toString();
    }

    private static String getPublished(String body) {
        for (String line : body.split("\n")) {
            if (line.trim().startsWith("published=")) {
                return line.trim();
            }
        }
        return "published=<not reported>";
    }

    private static byte[] buildBody(int[] valueLengths) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < valueLengths.length; i++) {
            sb.append("--").append(BOUNDARY).append(CRLF);
            // A two byte part name and no file name so that the part counts
            // towards the post size.
            sb.append("Content-Disposition: form-data; name=\"p").append(i).append('\"');
            sb.append(CRLF).append(CRLF);
            for (int j = 0; j < valueLengths[i]; j++) {
                sb.append('x');
            }
            sb.append(CRLF);
        }
        sb.append("--").append(BOUNDARY).append("--").append(CRLF);

        return sb.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    private static class PartsServlet extends HttpServlet {

        private static final long serialVersionUID = 1L;

        @Override
        protected void doPost(HttpServletRequest req, HttpServletResponse resp)
                throws ServletException, IOException {

            resp.setContentType("text/plain");
            resp.setCharacterEncoding("UTF-8");

            PrintWriter out = resp.getWriter();

            try {
                out.println("getParts=" + req.getParts().size());
            } catch (IllegalStateException ise) {
                out.println("getParts=IllegalStateException");
            }

            // The parts that parseParts() published on the internal request. An
            // over sized part must never appear here, whether or not the
            // application goes on to call getParts().
            Collection<Part> published = ((RequestFacade) req).request.parts;
            out.println("published=" +
                    (published == null ? "null" : Integer.toString(published.size())));
        }
    }
}
