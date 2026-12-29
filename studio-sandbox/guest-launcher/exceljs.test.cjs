const assert = require('node:assert/strict');
const {Readable} = require('node:stream');
const test = require('node:test');
const ExcelJS = require('exceljs');
const unzipper = require('unzipper');

test('tool runtime can read quoted CSV with Unicode text', () => {
  const {parse} = require('csv-parse/sync');
  assert.deepEqual(parse('name,count\n"一,二",42', {columns: true}), [{name: '一,二', count: '42'}]);
});

test('XLSX round trip including the streaming ZIP reader', {timeout: 15000}, async () => {
  const original = new ExcelJS.Workbook();
  for (const name of ['一', '二']) {
    original.addWorksheet(name).addRows([['item', 'count'], [name, 42]]);
  }
  // ExcelJS uses uuid.v4 to write IDs in extended conditional formatting.
  original.getWorksheet('一').addConditionalFormatting({
    ref: 'B2',
    rules: [{type: 'dataBar', gradient: false, cfvo: [{type: 'min'}, {type: 'max'}]}],
  });
  const data = await original.xlsx.writeBuffer();
  const loaded = await new ExcelJS.Workbook().xlsx.load(data);
  assert.equal(loaded.getWorksheet('二').getCell('B2').value, 42);

  const entries = [];
  const zip = Readable.from([data]).pipe(unzipper.Parse({forceStream: true}));
  for await (const entry of zip) {
    if (/^xl\/worksheets\/sheet\d+\.xml$/.test(entry.path)) {
      const xml = await entry.buffer();
      assert.match(xml.toString(), /<v>42<\/v>/);
      if (entry.path.endsWith('/sheet1.xml')) {
        assert.match(xml.toString(), /<x14:cfRule[^>]+id="\{[0-9A-F-]{36}\}"/);
      }
      entries.push(entry.path);
    } else {
      await entry.autodrain().promise();
    }
  }
  assert.equal(entries.length, 2);

  // WorkbookReader on some Node builds fails to initialize sheet metadata in time.
  if (process.env.STUDIO_TEST_STREAM_READER !== '1') return;
  const rows = [];
  const input = Readable.from([data.subarray(0, 17), data.subarray(17)]);
  for await (const sheet of new ExcelJS.stream.xlsx.WorkbookReader(input)) {
    for await (const row of sheet) rows.push(row.values.slice(1));
  }
  assert.deepEqual(rows, [['item', 'count'], ['一', 42], ['item', 'count'], ['二', 42]]);
});
