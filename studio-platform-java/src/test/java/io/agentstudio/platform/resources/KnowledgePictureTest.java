package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.id;
import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.identity.Accounts.Actor;
import io.agentstudio.platform.knowledge.KnowledgeModels;
import io.agentstudio.platform.knowledge.KnowledgeService;
import io.agentstudio.knowledge.elastic.KnowledgeElastic;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import javax.imageio.ImageIO;

class KnowledgePictureTest {
    private final KnowledgeServiceTest f = new KnowledgeServiceTest();

    @Test
    void captionProjectionAndImageQueriesReuseSecureOriginalAndTextEncoder() throws Exception {
        f.setup();
        String vision = id(), embed = id();
        String caption = "仓库出入库流程图，收货后进入质检环节";
        var models = new KnowledgeModels() {
            public List<Option> options(Actor owner) {
                return List.of(new Option(vision, 1, "vision", false, false, false, true),
                        new Option(embed, 1, "text", true, false, false, false));
            }

            public List<float[]> embed(Actor actor, Ref ref, List<Input> inputs, boolean query) {
                assertEquals(embed, ref.id());
                assertEquals(List.of(new Input(caption, "")), inputs);
                return List.of(new float[] {0, 2, 1});
            }

            public String describe(Actor actor, Ref ref, String image) {
                assertEquals(vision, ref.id());
                assertTrue(image.startsWith("data:image/jpeg;base64,"));
                return caption;
            }

            public double[] rerank(Actor actor, Ref ref, String question, List<String> passages) {
                throw new AssertionError();
            }
        };
        var service = new KnowledgeService(f.fixture.resources, f.fixture.api.blobs, null, models,
                KnowledgePeer.local(KnowledgeElastic.platform(java.util.Map.of()), Runnable::run));
        var input = JSON.createObjectNode().put("revision", "0").put("multimodal", true)
                .put("elastic", false).put("shareWithTenant", true).put("parentChild", true);
        input.putObject("embedding").put("id", embed).put("version", 1);
        input.putObject("vision").put("id", vision).put("version", 1);
        service.configure(f.owner, f.base, id(), input);
        var out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(6, 4, BufferedImage.TYPE_INT_RGB), "png", out);
        var png = out.toByteArray();
        String data = Base64.getEncoder().encodeToString(png);
        var upload = JSON.createObjectNode().put("name", "图例.png").put("contentBase64", data);
        String file = service.upload(f.owner, f.base, id(), upload).get("id").asText();
        var doc = service.document(f.owner, f.base, file);
        assertTrue(new ContractValidator("knowledge.v1.schema.json", "original").valid(doc));
        assertEquals("ready", doc.at("/document/indexStatus").asText());
        assertTrue(doc.at("/chunks/0/imageUrl").asText().endsWith("/" + file + "/original"));
        assertEquals(caption, doc.at("/chunks/0/caption").asText());
        assertArrayEquals(png, service.original(f.owner, f.base, file).content());
        var trial = JSON.createObjectNode().put("profileRevision", "1")
                .put("mode", "vector").put("imageDataUrl", "data:image/png;base64," + data);
        trial.putObject("retrieval").put("mode", "hybrid").put("vectorMin", 0.73);
        var results = service.test(f.owner, f.base, trial);
        assertEquals(0.73, results.at("/thresholds/vectorMin").asDouble());
        assertEquals("1", service.detail(f.owner, f.base).at("/processing/revision").asText());
        assertEquals(caption, results.at("/hits/0/chunk/caption").asText());
        assertEquals(1, results.at("/hits/0/vectorScore").asDouble(), 1e-5);
        assertTrue(results.path("stages").toString().contains("vision"));
        assertFalse(results.toString().contains("base64"));
        var text = service.test(f.owner, f.base, JSON.createObjectNode().put("mode", "text").put("query", "质检"));
        assertEquals(file, text.at("/hits/0/documentId").asText());
        assertThrows(Failure.class, () -> service.upload(f.owner, f.base, id(), upload.put("name", "伪装.jpg")));
        assertThrows(Failure.class, () -> service.test(f.owner, f.base,
                JSON.createObjectNode().put("mode", "vector").put("imageDataUrl", "https://example.org/img.jpg")));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"none","vision","write-features"})
    void embeddedImageIdentifierSurvivesIndependentQueriesRankingAndConfirmation(String interruptAt) throws Exception {
        f.setup();
        String vision = id(), embed = id(), ranker = id();
        String caption = "工单 ZKT-9316 于 2027年8月12日 登记，蓝鲸仓库北区七号柜";
        var batches = new java.util.ArrayList<List<String>>();
        int[] descriptions = {0}, generations = {0};
        var models = new KnowledgeModels() {
            public List<Option> options(Actor owner) {
                return List.of(new Option(vision, 1, "visual", false, false, false, true),
                        new Option(embed, 1, "text", true, false, false, false),
                        new Option(ranker, 1, "rank", false, true, false, false));
            }

            public List<float[]> embed(Actor actor, Ref ref, List<Input> inputs, boolean query) {
                assertEquals(embed, ref.id());
                if (query) batches.add(inputs.stream().map(Input::text).toList());
                else assertTrue(inputs.get(0).text().contains(caption));
                return inputs.stream().map(item -> new float[]{1, 0, 2}).toList();
            }

            public String describe(Actor actor, Ref ref, String image) {
                assertEquals(vision, ref.id());
                assertTrue(image.startsWith("data:image/jpeg;base64,"));
                return caption;
            }

            public String generate(Actor actor, Ref ref, String prompt) {
                generations[0]++;
                assertEquals(vision, ref.id());
                if (prompt.contains("\"documents\"")) {
                    assertTrue(prompt.contains("蓝鲸仓库"));
                    return "{\"summary\":\"仓储与工单定位\"}";
                }
                if (prompt.contains("\"passages\"")) {
                    assertTrue(prompt.contains(caption));
                    assertFalse(prompt.contains("模拟摘要"));
                    return "{\"keep\":[0]}";
                }
                if (prompt.contains("\"expansions\"")) {
                    assertTrue(prompt.contains("\"rewrite\""));
                    assertTrue(prompt.contains("仓储与工单定位"));
                    assertTrue(prompt.contains("库位 = 存放位置"));
                    assertTrue(prompt.contains("提炼实体"));
                    assertTrue(prompt.contains("行业术语"));
                    return """
                           {"rewrite":"ZKT-9316 库位","expansions":["ZKT-9316 存放位置","ZKT-9316 库位","错误 ZKT-1111"]}
                           """;
                }
                if (prompt.contains("\"queries\"")) {
                    assertTrue(prompt.contains("仓储与工单定位"));
                    assertTrue(prompt.contains("库位 = 存放位置"));
                    if (prompt.contains("提炼实体"))
                        return "{\"intent\":\"位置\",\"queries\":[\"ZKT-9316 库位\"]}";
                    assertTrue(prompt.contains("行业术语"));
                    return "{\"intent\":\"位置\",\"queries\":[\"ZKT-9316 存放位置\",\"ZKT-9316 库位\",\"错误 ZKT-1111\"]}";
                }
                assertTrue(prompt.contains(caption));
                return """
                       {"summary":"模拟摘要","entities":["蓝鲸仓库"],"keywords":["工单"],"times":["2027年8月12日"],
                        "faq":[{"question":"工单对应哪个柜子？","answer":"七号柜","evidence":"北区七号柜"}]}
                       """;
            }

            public double[] rerank(Actor actor, Ref ref, String question, List<String> passages) {
                assertEquals(ranker, ref.id());
                assertEquals("ZKT-9316 库位", question);
                assertEquals(1, passages.size());
                assertTrue(passages.get(0).contains(caption));
                assertFalse(passages.get(0).contains("模拟摘要"));
                return new double[]{0.93};
            }
        };
        var peer = KnowledgePeer.local(KnowledgeElastic.platform(java.util.Map.of()), Runnable::run);
        var service = new KnowledgeService(f.fixture.resources, f.fixture.api.blobs, null, models,
                (action,actor,body,callback)->peer.invoke(action,actor,body,!action.equals("build")?callback:(op,data)->{
                    if (op.equals("describe")) descriptions[0]++;
                    var result = callback.call(op,data);
                    if (op.equals(interruptAt) || op.equals("checkpoint") && interruptAt.equals(data.path("stage").asText()))
                        throw new InterruptedException();
                    return result;
                }));
        var cfg = JSON.createObjectNode().put("revision", "0").put("multimodal", true)
                .put("elastic", false).put("shareWithTenant", true).put("parentChild", true);
        cfg.putObject("embedding").put("id", embed).put("version", 1);
        cfg.putObject("vision").put("id", vision).put("version", 1);
        cfg.putObject("generation").put("id", vision).put("version", 1);
        cfg.putObject("rerank").put("id", ranker).put("version", 1);
        cfg.putObject("retrieval").put("mode", "hybrid").put("fusion", "rrf").put("rerankMin", 0.6);
        var flags = cfg.putObject("enrichment").put("queryRewrite", true).put("queryExpand", true)
                .put("semanticConfirm", true).put("chunkSummary", true).put("faq", true)
                .put("entities", true).put("keywords", true).put("times", true);
        flags.putObject("queryPolicy").put("rewrite", "keywords").put("expand", "domain")
                .put("limit", 3).put("vocabulary", "库位 = 存放位置");
        service.configure(f.owner, f.base, id(), cfg);
        var pdf = new ByteArrayOutputStream();
        try (var document = new PDDocument()) {
            var page = new PDPage();
            document.addPage(page);
            var bitmap = new BufferedImage(360, 120, BufferedImage.TYPE_INT_RGB);
            var drawing = bitmap.createGraphics();
            drawing.setColor(java.awt.Color.WHITE);
            drawing.drawString("ZKT-9316", 30, 65);
            drawing.dispose();
            try (var stream = new PDPageContentStream(document, page)) {
                stream.beginText();
                stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                stream.newLineAtOffset(42, 700);
                stream.showText("Monthly maintenance record");
                stream.endText();
                stream.drawImage(LosslessFactory.createFromImage(document, bitmap), 42, 500, 360, 120);
            }
            document.save(pdf);
        }
        var upload = JSON.createObjectNode().put("name", "record.pdf")
                .put("contentBase64", Base64.getEncoder().encodeToString(pdf.toByteArray()));
        String file = service.upload(f.owner, f.base, id(), upload).get("id").asText();
        if (!"none".equals(interruptAt)) {
            Thread.interrupted();
            var request = JSON.createObjectNode().put("id",file).put("baseId",f.base);
            var paused = service.activity(f.owner,"tasks",request);
            assertEquals("paused",paused.path("status").asText());
            assertEquals(interruptAt.equals("vision")?"enrichment":"embedding",paused.path("nextStage").asText());
            service.close();
            service = new KnowledgeService(f.fixture.resources, f.fixture.api.blobs, null, models,
                    (action,actor,body,callback)->peer.invoke(action,actor,body,!action.equals("build")?callback:(op,data)->{
                        if (op.equals("describe")) descriptions[0]++;
                        return callback.call(op,data);
                    }));
            service.resume(f.owner,f.base,file,id(),JSON.createObjectNode().put("generation",paused.get("generation").asText())
                    .put("revision",paused.get("revision").asText()));
        }
        assertEquals(1,descriptions[0]);
        assertEquals(2,generations[0]);
        var trace = service.activity(f.owner,"tasks",JSON.createObjectNode().put("baseId",f.base).put("id",file));
        assertEquals(1,trace.at("/featureTotals/faq").asInt());
        var graph = service.graph(f.owner,f.base,file);
        assertEquals(file,graph.path("id").asText());
        assertEquals("蓝鲸仓库",graph.at("/chunks/0/entities/0").asText());
        assertEquals("工单",graph.at("/chunks/0/keywords/0").asText());
        assertEquals(3, graph.at("/chunks/0").size());
        assertFalse(graph.path("chunkRevision").asText().isBlank());
        assertEquals(1,trace.path("pictures").asInt());
        var calls = new java.util.ArrayList<String>();
        for (var step : trace.path("steps")) for (var call : step.path("calls")) {
            assertEquals(step.get("stage"),call.get("stage"));
            calls.add(call.path("op").asText());
            assertTrue(call.has("model"));
            assertFalse(call.has("prompt") || call.has("image"));
        }
        assertEquals(List.of("describe","generate","embed","summary"),calls);
        var doc = service.document(f.owner, f.base, file);
        assertEquals("ready", doc.at("/document/indexStatus").asText(), doc.at("/document/indexError").asText());
        assertFalse(doc.at("/chunks/0/text").asText().contains("ZKT-9316"));
        assertEquals("2027年8月12日", doc.at("/chunks/0/times/0").asText());
        assertEquals("七号柜", doc.at("/chunks/0/faq/0/answer").asText());
        assertTrue(service.picture(f.owner, f.base, file, 0).length > 0);
        var result = service.test(f.owner, f.base, JSON.createObjectNode().put("query", "ZKT-9316 在哪里"));
        assertEquals(4, generations[0], "一次联合改写与扩写，另一次进行语义确认");
        assertEquals(List.of(List.of("ZKT-9316 在哪里", "ZKT-9316 库位", "ZKT-9316 存放位置")), batches);
        assertEquals("query_rewrite", result.at("/queryOrigins/0").asText());
        assertEquals("query_expand", result.at("/queryOrigins/1").asText());
        assertEquals(0.6, result.at("/thresholds/rerankMin").asDouble());
        assertEquals(file, result.at("/hits/0/documentId").asText());
        assertEquals(caption, result.at("/hits/0/chunk/imageCaptions/0").asText());
        assertEquals(doc.at("/chunks/0/chunkId"), result.at("/hits/0/chunk/chunkId"));
        assertTrue(result.at("/hits/0/chunk/imageUrls/0").asText().endsWith("/images/0"));
        assertTrue(result.path("stages").toString().contains("semantic_confirm"));
    }

    @Test
    void smallChildKeepsItsSourceAndExpandsOnlyWithinHeading() throws Exception {
        f.setup();
        var text = "# 制度一\n" + "一般退货流程。".repeat(128) + "\n请携带凭证。\n# 制度二\n特别条款";
        var upload = JSON.createObjectNode().put("name", "退货.md").put("contentBase64",
                Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8)));
        f.service.upload(f.owner, f.base, id(), upload);
        var hit = f.service.search(f.owner.principal(), f.pins, "携带凭证").get(0);
        assertTrue(hit.at("/chunk/index").asInt() > 0);
        assertTrue(hit.at("/chunk/parentText").asText().contains("一般退货流程"));
        assertFalse(hit.at("/chunk/parentText").asText().contains("特别条款"));
    }
}
