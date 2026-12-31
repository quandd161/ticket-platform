# ADR-0034: Trang soát vé trên điện thoại

- Trạng thái: Accepted — 2026-12-31
- Liên quan: [ADR-0018](0018-qr-tickets-and-gate.md), [ADR-0033](0033-organizer-staff.md)

## Bối cảnh

Ban tổ chức đã tự thêm được máy quét và người soát vé, nhưng những người đó chỉ có API để gọi. Cần một thứ mở được ngay trên điện thoại họ đang có, và vẫn chạy khi cổng mất mạng.

## Quyết định

1. **Một trang web (`/gate.html`), không phải ứng dụng cài đặt.** Cùng cách viết với hai trang kia: JS thuần, không có bước build.
2. **Service worker giữ cả trang trong máy**, nên mở lại được khi mất mạng. Nó luôn trả bản đã lưu rồi tải bản mới cho lần mở sau, để mọi file cùng một phiên bản.
   Phạm vi là `/gate`, trang mua vé không đi qua nó. `GatePageTests` bắt lỗi quên thêm file vào danh sách.
3. **Có mạng thì server quyết.** Trang chỉ tự từ chối những gì không bao giờ đổi lại: chữ ký sai, sai suất diễn, vé đã chết, vé máy này biết là đã dùng.
4. **Chờ server quá 2,5 giây thì tự quyết**, vì mạng ở cổng hay treo hơn là đứt hẳn. Lượt gửi bù dùng lại `scanId` của lượt đang treo, nên server xử lý cả hai vẫn chỉ tính một.
   Sau đó trang không hỏi server ở từng lượt nữa, mà cứ 5 giây thử lại một lần cho tới khi có mạng.
5. **Ghi lượt quét xuống đĩa (IndexedDB) trước, hiện "MỜI VÀO" sau.** Lượt này là bằng chứng duy nhất vé đã dùng. Không ghi được thì không cho vào. Chỉ xoá khi server đã trả lời.
6. **Hết phiên lúc mất mạng thì vẫn soát tiếp.** Có mạng lại mà server trả `401` thì trang dừng và bắt đăng nhập, để máy bị tắt ở trang Nhân sự không quét được nữa. Các lượt còn nợ vẫn nằm trong máy.
7. **Đọc QR bằng jsQR 1.4.0**, để sẵn trong `static/vendor` (Apache-2.0, giữ nguyên file gốc). `BarcodeDetector` có sẵn của trình duyệt không có trên iPhone, và dùng cả hai thì phải thử hai đường.
   Ảnh được làm mượt 3×3 trước khi đọc, xen kẽ với ảnh nguyên. Với ảnh giả lập có nhiễu hạt như chụp trong tối, ở 640×640:

   | Ảnh | Để nguyên | Làm mượt |
   |---|---|---|
   | Nhiễu, thẳng, mã chiếm 65–70% khung | 1/10 | 10/10 |
   | Nhiễu, nghiêng 9°, mã chiếm 65–70% khung | 0/10 | 10/10 |
   | Không nhiễu (thẳng, nghiêng, nhoè) | 10/10 | 10/10 |

8. **Vé hợp lệ thì tự quét tiếp sau 1,6 giây; vé bị từ chối thì phải bấm.** Kết quả có chữ, ký hiệu, tiếng và rung, không chỉ có màu. Mã còn nằm trước ống kính thì không bị quét lại.
9. **Đăng nhập bằng tài khoản có sẵn** (`GATE`, `ORGANIZER`, `ADMIN`). Tài khoản `GATE` không bị hỏi xác minh email và vào thẳng trang này. `GET /api/gate/performances` liệt kê các suất được soát, từ hôm qua
   tới 30 ngày nữa.
10. **Có mạng thì cứ 5 giây trang hỏi một lần: cổng khác vừa dùng vé nào, vé nào vừa chết.** Trả lời được cất trong máy, nên lúc mất mạng trang chỉ không biết những gì xảy ra sau lần hỏi cuối;
    trang hiện giờ đó cho người soát. Hỏi đều như vậy cũng làm trang tự nhận ra mất mạng, không đợi tới lượt quét đầu tiên phải chờ 2,5 giây.
    - Lần đầu tải tất cả, sau đó chỉ phần mới (`GET .../bundle?since=<cursor>`). Suất có 40.000 vé đã vào: lần đầu 2,1 MB, các lần sau khoảng 240 byte khi không có gì mới.
    - **Mốc là mã transaction của Postgres, không phải giờ quét.** Lượt offline gửi về muộn mang giờ cũ, hỏi theo giờ thì sót đúng những lượt cần biết nhất. Trigger ghi mã transaction vào
      `ticket.closed_in` khi vé rời `ISSUED`; mốc trả về là `xmin` của snapshot, tức mã nhỏ nhất còn đang chạy. Nhờ vậy transaction bắt đầu trước mà COMMIT sau vẫn nằm trong lần hỏi kế tiếp.
      Đổi lại một vé có thể được gửi hai lần, và trang gộp theo id.
    - Mốc kèm timeline của Postgres. Bản sao lên làm chủ thì timeline đổi, server thấy mốc lạ và trả lại từ đầu.

## Phương án đã cân nhắc

| Phương án | Lý do không chọn |
|---|---|
| Ứng dụng Android/iOS | Hai bộ code, phải qua cửa hàng ứng dụng; người soát vé thường chỉ làm một buổi |
| Tải thư viện QR từ CDN | Mất mạng là không có, và CSP phải mở cho nơi khác |
| Service worker hỏi mạng trước, không được mới dùng bản lưu | Mạng chập chờn thì trang mở rất chậm, và có thể ghép file của hai phiên bản |
| Mất mạng thì chờ và hỏi lại server | Tắc cổng, xem ADR-0018 |
| Mốc là số thứ tự (sequence) | Số nhỏ có thể COMMIT sau số lớn, máy quét đã đi qua thì không bao giờ thấy |
| Mốc là giờ ghi, mỗi lần hỏi lùi lại một phút | Tải trùng cả phút lượt quét mỗi 5 giây, mà transaction nào dài hơn một phút thì vẫn sót |
| Giữ một kết nối SSE cho mỗi máy | Vẫn phải có đường tải bù sau khi đứt, mà 5 giây đã đủ gần |

## Hệ quả

- **Camera và kiểm tra chữ ký chỉ chạy khi trang mở bằng HTTPS** (hoặc `localhost`). Gateway của bản tách có HTTPS (ADR-0035); cách thử trên điện thoại thật nằm ở [hướng dẫn](../huong-dan.md).
- Trình duyệt phải có Ed25519 trong WebCrypto. Không có, hoặc đang ở chế độ ẩn danh không cho cất dữ liệu, thì trang nói trước rằng máy này chỉ soát được khi có mạng.
- Phải mở suất diễn một lần lúc còn mạng. Vé bán sau lúc đó vẫn soát được, vì chữ ký là đủ.
- **Hai máy cùng mất mạng vẫn cho cùng một vé vào hai lần.** Máy mất mạng cũng không biết vé vào ở cổng khác sau lần hỏi cuối. Trang liệt kê các vé như vậy sau khi gửi bù.
- Mỗi máy đang soát gửi một request mỗi 5 giây.
- Khôi phục DB từ bản lưu `pg_dump` thì mã transaction bắt đầu lại từ đầu. Mốc lớn hơn mã hiện tại bị coi là mốc lạ; nếu mã mới đã vượt mốc cũ thì server không nhận ra, và phải xoá dữ liệu trang trên máy quét.
- Xoá dữ liệu trình duyệt khi còn lượt chưa gửi thì mất các lượt đó. Trang luôn hiện số lượt còn nợ.
- Bản nhiều vùng: danh sách chỉ có suất diễn của cụm mặc định ở vùng đang mở.

## Kiểm chứng

- `OrganizerAccessTests`: máy quét chỉ thấy suất của ban mình. `GatePageTests`: đủ file để mở khi mất mạng. `TicketFlowTests`: phần mới gồm cả lượt gửi bù có giờ cũ, transaction COMMIT muộn, và mốc của DB khác.
- Chrome ở chế độ thật, cỡ màn hình điện thoại, server tắt hẳn hoặc treo giữa chừng: vé hợp lệ, quét lại, đã vào ở cổng khác, sai suất, đã huỷ, giả; mở lại trang khi mất mạng; hết phiên rồi gửi bù.
  Cổng B quét, gửi bù lượt của một giờ trước, và một vé bị huỷ: máy A mất mạng ngay sau đó vẫn từ chối cả ba, cả khi đóng trang mở lại.
  Sau cùng số vé đã dùng và số sự cố trong DB khớp với những gì trang đã hiện.
- **Chưa thử trên điện thoại thật**: camera, đèn pin, rung, giữ màn hình sáng, và toàn bộ Safari trên iPhone. Camera khi thử là hình giả lập.
