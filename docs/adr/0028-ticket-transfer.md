# ADR-0028: Tặng vé

- Trạng thái: Accepted — 2026-12-31
- Liên quan: [ADR-0018](0018-qr-tickets-and-gate.md), [ADR-0022](0022-resale.md), [ADR-0026](0026-cancel-reschedule-return.md)

## Bối cảnh

Mua hộ bạn bè là chuyện thường: một người mua 4 vé rồi chia ra. Chỉ gửi ảnh QR thì cả hai cùng cầm một mã, ai tới trước người đó vào. Nhưng đổi chủ miễn phí
cũng là đường vòng qua mọi luật của chợ bán lại: trần giá, giới hạn mỗi người, và tiền hoàn về đúng người đã trả.

## Quyết định

1. **Người nhận phải đồng ý.** Người gửi nhập email, vé vẫn là của họ tới khi bên kia nhận. Gõ nhầm email thì rút lại được, không mất vé.
2. **Đổi chủ như bán lại**: vé cũ chết, vé mới có mã mới (`TicketingApi.gift`). Đóng 2 giờ trước giờ diễn vì cùng lý do: máy quét phải kịp tải danh sách mã đã chết.
3. **Lời mời không khoá vé.** Người gửi vẫn vào cửa, bán lại hoặc trả vé được; việc nào tới dòng vé trước thì thắng, lời mời chết theo. Đang có người trả tiền mua
   vé đó ở chợ thì chưa nhận được.
4. **Vé nhớ khoản tiền của nó.** `ticket.paid_as` là vé lúc được trả tiền, `ticket.gift_from` là người đã trả (NULL nếu chính là chủ vé). Trần giá và tiền hoàn tìm theo
   `paid_as`: vé mua lại 500.000 đ mà tặng đi rồi nhận về thì vẫn chỉ hoàn 500.000 đ, không phải giá gốc.
5. **Vé được tặng chỉ có hai đường: vào cửa, hoặc trả về cho người đã trả tiền.** Không bán lại, không tặng tiếp, không đổi lấy tiền. Người trả tiền nhận lại thì có đủ
   quyền như trước.
6. **Suất diễn huỷ thì tiền về người đã trả, thư tới cả hai.** Người được tặng không có đơn nào nên phải gửi riêng cho họ.

## Phương án đã cân nhắc

| Phương án | Lý do không chọn |
|---|---|
| Chuyển ngay, không cần đồng ý | Gõ nhầm một chữ là vé thuộc về người lạ |
| Gửi một đường link, ai mở thì nhận | Link bị chuyển tiếp hay lộ là mất vé; và là cách trao tay tiện nhất cho phe vé |
| Cho người được tặng bán lại, trần giá 0 đ hoặc giá gốc | 0 đ thì vô nghĩa; giá gốc thì tặng thành cách bán hộ: tiền của người này chảy về túi người kia |
| Lần theo chuỗi `replaces` để tìm khoản tiền | Chuỗi lẫn cả lần bán lại lẫn lần tặng; ghi sẵn hai cột thì mỗi lần hỏi chỉ đọc một dòng |

## Hệ quả

- **Không chặn được tiền trao tay ngoài hệ thống.** Phe vé vẫn có thể thu tiền rồi "tặng". Luật ở trên chỉ làm vé không đi tiếp được sau lần đó. Chưa có giới hạn số vé một
  người được nhận.
- Phản hồi `recipient-not-found` cho biết một email có tài khoản hay không (đăng ký tài khoản cũng vậy). Giới hạn 10 lần rồi 1 lần mỗi 20 giây.
- Hai vùng: người nhận được tìm ở cụm giữ vé trước, rồi tới cụm kia. Có tài khoản ở cả hai cụm thì vé về tài khoản ở cụm giữ vé. `GET /api/transfers` chỉ thấy lời mời của
  một cụm, như `/api/resale/listings/mine`.
- Thư báo dời giờ có câu "bạn trả vé và nhận lại tiền" cũng tới người được tặng, dù họ phải trả vé về người mua trước.

## Kiểm chứng

- `TransferFlowTests`: nhận, bán, quét cửa cùng lúc trên một vé; tặng vé mua lại rồi hoàn tiền; huỷ suất diễn; bảy cách làm hỏng dữ liệu mà `transferMismatches` phải thấy.
