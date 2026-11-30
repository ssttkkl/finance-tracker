import java.nio.file.Files;
import java.nio.file.Path;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;

class CcbLateWide {
    public static void main(String[] args) throws Exception {
        try (var book = new HSSFWorkbook(); var output = Files.newOutputStream(Path.of(args[0]))) {
            var sheet = book.createSheet();
            String[][] rows = {
                {"中国建设银行个人活期账户全部交易明细"},
                {"卡号/账号：12345678 起始日期：20260201 结束日期：20260415"},
                {"序号", "交易日期", "交易金额", "账户余额", "币别"},
                {"1", "20260202", "-1.00", "100.00", "人民币"},
                {"2", "20260203", "2.00", "102.00", "人民币"},
                {"3", "20260204", "3.00", "105.00", "人民币"},
            };
            for (int index = 0; index < rows.length; index++) {
                var row = sheet.createRow(index);
                for (int column = 0; column < rows[index].length; column++) {
                    row.createCell(column).setCellValue(rows[index][column]);
                }
            }
            sheet.getRow(rows.length - 1).createCell(128).setCellValue("invalid tail");
            book.write(output);
        }
    }
}
