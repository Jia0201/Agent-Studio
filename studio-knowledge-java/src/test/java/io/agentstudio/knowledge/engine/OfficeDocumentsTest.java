package io.agentstudio.knowledge.engine;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;

import org.apache.poi.hslf.usermodel.HSLFSlideShow;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.sl.usermodel.SlideShow;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

class OfficeDocumentsTest {
    @Test
    void rowGroupsResetForEachSheetAndKeepTheirColumnNames() throws Exception {
        for (String ext : new String[]{"xls","xlsx"}) {
            try (Workbook book = ext.equals("xls") ? new HSSFWorkbook() : new XSSFWorkbook();
                    var out = new ByteArrayOutputStream()) {
                for (String name : new String[]{"北区","南区"}) {
                    var sheet = book.createSheet(name);
                    sheet.createRow(0).createCell(0).setCellValue("姓名");
                    for (int i = 1; i <= 3; i++) sheet.createRow(i).createCell(0).setCellValue(name + i);
                }
                book.write(out);
                var config = io.agentstudio.knowledge.KnowledgeSupport.JSON.createObjectNode()
                        .put("tableMode","rows").put("rowsPerChunk",2);
                var parts = KnowledgeEngine.parse("book." + ext, out.toByteArray(), config);
                assertEquals(4, parts.size());
                assertTrue(parts.get(0).text().contains("姓名=北区2"));
                assertEquals(4, parts.get(1).startLine());
                assertEquals("南区", parts.get(2).heading());
                assertEquals(1, parts.get(2).startLine());
                assertEquals(6, KnowledgeEngine.parse("book." + ext, out.toByteArray(), config.put("rowsPerChunk",1)).size());
                config.put("tableMode", "whole").remove("rowsPerChunk");
                assertEquals(2, KnowledgeEngine.parse("book." + ext, out.toByteArray(), config).size());
            }
        }
    }

    @Test
    void spreadsheetRetainsVisibleSheetAndRowNumbersAndNeverEvaluatesFormulas() throws Exception {
        for (String ext : new String[] {"xls", "xlsx"}) {
            try (Workbook book = ext.equals("xls") ? new HSSFWorkbook() : new XSSFWorkbook();
                    var out = new ByteArrayOutputStream()) {
                book.createSheet("内部").createRow(0).createCell(0).setCellValue("隐藏工作表");
                var sheet = book.createSheet("产品单价");
                book.setActiveSheet(1);
                book.setSheetHidden(0, true);
                var header = sheet.createRow(2);
                header.createCell(0).setCellValue("型号");
                header.createCell(1).setCellValue("数量");
                header.createCell(2).setCellValue("隐藏列");
                sheet.setColumnHidden(2, true);
                var row = sheet.createRow(5);
                row.createCell(0).setCellValue("A-152");
                row.createCell(1).setCellFormula("1+2");
                var secret = sheet.createRow(8);
                secret.createCell(0).setCellValue("隐藏行");
                secret.setZeroHeight(true);
                book.write(out);
                var chunks = KnowledgeEngine.parse("sheet." + ext, out.toByteArray());
                assertEquals(1, chunks.size());
                var hit = chunks.get(0);
                assertEquals(2, hit.page());
                assertEquals(3, hit.startLine());
                assertEquals(6, hit.endLine());
                assertEquals("产品单价", hit.heading());
                assertTrue(hit.text().contains("型号=A-152"));
                assertTrue(hit.text().contains("=1+2"));
                assertFalse(hit.text().contains("隐藏"));
            }
        }
    }

    @Test
    void bothSlideFormatsPreservePageNumbersAcrossBlankAndHiddenSlides() throws Exception {
        for (String ext : new String[] {"ppt", "pptx"}) {
            try (SlideShow<?, ?> deck = ext.equals("ppt") ? new HSLFSlideShow() : new XMLSlideShow();
                    var out = new ByteArrayOutputStream()) {
                deck.createSlide().createTextBox().setText("First");
                deck.createSlide();
                var hidden = deck.createSlide();
                hidden.createTextBox().setText("Secret");
                hidden.setHidden(true);
                deck.createSlide().createTextBox().setText("Last");
                deck.write(out);
                var chunks = KnowledgeEngine.parse("deck." + ext, out.toByteArray());
                assertEquals(2, chunks.size());
                assertEquals(1, chunks.get(0).page());
                assertEquals(4, chunks.get(1).page());
                assertTrue(chunks.get(1).text().contains("Last"));
            }
        }
    }
}
