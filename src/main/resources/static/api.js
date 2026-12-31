// Gọi API: token, Idempotency-Key, thử lại khi quá tải, đồng hồ theo giờ server.
const store = {
  get(key) { try { return JSON.parse(localStorage.getItem(key)); } catch { return null; } },
  set(key, value) { try { value == null ? localStorage.removeItem(key) : localStorage.setItem(key, JSON.stringify(value)); } catch { /* trình duyệt chặn lưu */ } },
};

export const session = {
  get: () => { const s = store.get('session'); return s && new Date(s.expiresAt) > new Date() ? s : null; },
  set: (s) => { store.set('session', s); dispatchEvent(new Event('session')); },
};

let device = store.get('device');
if (!device) store.set('device', device = crypto.randomUUID ? crypto.randomUUID() : [...crypto.getRandomValues(new Uint8Array(16))].map((b) => b.toString(16).padStart(2, '0')).join(''));

let skew = 0;
export const now = () => Date.now() + skew;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

/** crypto.randomUUID chỉ có ở HTTPS và localhost. */
export const newKey = () => [...crypto.getRandomValues(new Uint8Array(16))].map((b) => b.toString(16).padStart(2, '0')).join('');

export class ApiError extends Error {
  constructor(status, body) {
    super(messages[body?.title] || body?.detail || (status ? `Có lỗi (${status})` : 'Không kết nối được, kiểm tra mạng rồi thử lại'));
    this.status = status;
    this.type = body?.title;
    this.body = body || {};
  }
}

// Gửi lại cũng ra đúng kết quả cũ: GET, và POST có cùng Idempotency-Key hoặc vốn idempotent. Mọi POST ở trang này đều thuộc loại đó, trừ đăng ký.
const again = new Set(['too-busy', 'service-unavailable', 'request-in-progress', 'quota-not-settled', 'hold-not-settled', 'region-unavailable']);

export async function api(method, path, body, { headers = {}, key, blob, tries = 4, timeout } = {}) {
  const idempotencyKey = key || newKey();
  for (let attempt = 1; ; attempt++) {
    const h = { ...headers, 'X-Device-Id': device };
    const s = session.get();
    if (s) h.Authorization = `Bearer ${s.accessToken}`;
    if (method === 'POST') h['Idempotency-Key'] = idempotencyKey;
    if (body !== undefined) h['Content-Type'] = 'application/json';
    let res, error;
    try {
      res = await fetch(path, { method, headers: h, body: body === undefined ? undefined : JSON.stringify(body), signal: timeout && AbortSignal.timeout(timeout) });
    } catch {
      error = new ApiError(0);
    }
    if (res?.ok) {
      if (blob) return res.blob();
      if (res.status === 204) return null;
      let json;
      try { json = JSON.parse(await res.text() || 'null'); } catch { throw new ApiError(0); }   // đứt giữa chừng, hoặc trang đăng nhập của wifi trả lời thay
      // Câu trả lời lấy từ bộ nhớ đệm mang giờ cũ
      if (json?.serverTime && !res.headers.get('Age') && !path.endsWith('/prices')) skew = new Date(json.serverTime) - Date.now();
      return json;
    }
    if (res) error = new ApiError(res.status, await res.json().catch(() => null));
    if (error.status === 401 && path === '/api/auth/login') throw new ApiError(401, { title: 'wrong-login' });
    if (error.status === 401 && s) {
      session.set(null);
      if (method === 'GET') continue;   // phiên đã bị đóng ở nơi khác: trang công khai vẫn phải xem được
    }
    if (attempt >= tries || !(error.status === 0 || again.has(error.type) || (error.status >= 502 && !error.type))) throw error;
    await sleep((Number(res?.headers.get('Retry-After')) || 0.4 * 2 ** attempt) * 1000 * (0.7 + Math.random() * 0.6)); // lệch nhau, để không cùng quay lại một lúc
  }
}

const messages = {
  'too-busy': 'Đang quá đông, thử lại sau vài giây',
  'service-unavailable': 'Hệ thống đang bận, thử lại sau vài giây',
  'hold-not-settled': 'Vé đang được ghi nhận, thử lại sau vài giây',
  'rate-limited': 'Bạn thao tác hơi nhanh, chờ một chút rồi thử lại',
  unauthenticated: 'Bạn cần đăng nhập lại',
  'email-taken': 'Email này đã có tài khoản',
  'email-not-verified': 'Cần xác minh email trước khi lấy vé',
  'wrong-code': 'Mã chưa đúng hoặc đã hết hạn',
  'wrong-login': 'Email hoặc mật khẩu chưa đúng',
  'wrong-password': 'Mật khẩu hiện tại chưa đúng',
  'code-already-used': 'Mỗi mã chỉ dùng được một lần, chờ ứng dụng hiện mã mới',
  'two-factor-code-required': 'Cần nhập mã từ ứng dụng xác thực',
  'two-factor-blocked': 'Sai mã quá nhiều lần, chờ 15 phút rồi thử lại',
  'two-factor-setup-expired': 'Đã quá 10 phút, hãy cài lại từ đầu',
  'two-factor-mandatory': 'Quản trị viên luôn phải dùng đăng nhập hai lớp',
  'account-locked': 'Tài khoản này đang bị khoá, hãy liên hệ ban tổ chức',
  'code-expired': 'Mã đã hết hạn hoặc sai quá nhiều lần, hãy xin mã mới',
  'code-just-sent': 'Mã vừa được gửi, chờ một phút rồi hãy xin lại',
  'seat-unavailable': 'Có người vừa lấy ghế này, chọn ghế khác nhé',
  'orphan-seat': 'Cách chọn này để lại một ghế lẻ (viền đỏ). Lấy thêm ghế đó hoặc dời sang bên cạnh',
  'sold-out': 'Không còn đủ vé',
  'no-adjacent-seats': 'Không còn đủ ghế liền nhau, thử số lượng ít hơn',
  'limit-exceeded': 'Quá số vé mỗi người được mua ở suất này',
  'sale-not-open': 'Suất này hiện không mở bán',
  'sale-access-required': 'Đợt bán này cần có quyền mua',
  'invalid-access-code': 'Mã mời không đúng',
  'registration-closed': 'Đã hết giờ đăng ký',
  'queue-required': 'Lượt vào của bạn đã hết, vào lại hàng chờ nhé',
  'hold-expired': 'Đã hết thời gian giữ vé',
  'order-expired': 'Đơn đã hết hạn, vé đã được trả lại',
  'voucher-invalid': 'Mã giảm giá không dùng được cho đơn này',
  'voucher-exhausted': 'Mã giảm giá đã hết lượt',
  'voucher-already-used': 'Bạn đã dùng mã giảm giá này rồi',
  'gateway-unavailable': 'Cổng thanh toán đang không trả lời. Vé vẫn được giữ, thử lại sau vài giây',
  'transaction-closed': 'Giao dịch này đã đóng, hãy mở lại',
  'payment-in-progress': 'Đang chờ kết quả thanh toán',
  'performance-cancelled': 'Suất diễn này đã bị huỷ',
  'listing-unavailable': 'Vé này vừa có người khác giữ',
  'own-listing': 'Đây là vé do chính bạn đăng',
  'already-listed': 'Vé này đang được đăng bán rồi',
  'price-not-allowed': 'Giá bán không được cao hơn số tiền đã trả',
  'resale-closed': 'Chợ bán lại của suất này đã đóng',
  'returns-closed': 'Suất này không nhận trả vé',
  'ticket-not-usable': 'Vé này đã dùng, đã trả hoặc đã đổi chủ',
  'ticket-being-sold': 'Đang có người trả tiền mua vé này',
  'gifted-ticket': 'Vé được tặng chỉ có thể trả về cho người đã mua',
  'recipient-not-found': 'Chưa có tài khoản nào đã xác minh với email này',
  'already-offered': 'Vé này đang được mời người khác, rút lại trước đã',
  'transfer-closed': 'Đã quá giờ đổi chủ vé của suất này',
  'gate-only': 'Tài khoản này không được soát vé, hãy dùng tài khoản của máy quét',
  // trang ban tổ chức
  'admin-only': 'Việc này cần tài khoản quản trị viên',
  'two-factor-not-set-up': 'Quản trị viên phải bật đăng nhập hai lớp trước',
  'not-your-event': 'Đây không phải sự kiện của ban tổ chức bạn',
  'organizer-exists': 'Đã có ban tổ chức tên này',
  'own-account': 'Không tự đổi quyền, khoá hay gỡ tài khoản của mình được, hãy nhờ người khác',
  'already-member': 'Người này đang làm việc đó cho bạn rồi',
  'already-staff': 'Tài khoản này đang giữ quyền khác. Muốn nhận lời thì nhờ nơi cũ gỡ bạn ra trước, hoặc dùng email khác',
  'invite-gone': 'Lời mời này đã được rút lại hoặc hết hạn',
  'sale-phase-overlap': 'Đợt này chồng giờ với một đợt khác',
  'sale-phase-started': 'Đợt này đã mở hoặc sắp mở trong vài giây nữa, chỉ còn đổi được giờ đóng',
  'sale-phase-ended': 'Đợt này đã đóng nên không kéo dài được nữa, hãy tạo đợt mới',
  'sale-phase-registered': 'Đã có người đăng ký bốc thăm nên không xoá được, hãy dời giờ thay vì xoá',
  'lottery-drawn': 'Đã bốc thăm xong, không đổi được hạn đăng ký và số người trúng',
  'sale-closed': 'Suất này không bán nữa',
  'price-out-of-range': 'Giá đang nằm ngoài khoảng cho phép: sửa khoảng giá động hoặc đổi giá trước',
  'price-change-too-slow': 'Chưa đổi được giá vì hệ thống đang bận, thử lại nhé',
  'voucher-exists': 'Mã này đã có rồi',
  'payout-not-withheld': 'Khoản này không còn bị giữ',
  'ticket-already-used': 'Vé đã vào cửa nên không thu hồi được',
  'ticket-reissued': 'Vé này đã đổi chủ, hãy thu hồi vé mới thay cho nó',
};
