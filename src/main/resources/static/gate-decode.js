// Worker đọc QR trong ảnh camera: chạy riêng để hình trên màn hình không giật.
importScripts('/vendor/jsqr-1.4.0.js');

/** Trung bình 3×3. Ảnh chụp trong tối đầy nhiễu hạt: để nguyên thì thư viện đọc được 0–1 trong 10 mã, làm mượt thì 10 trong 10 (ADR-0034). */
function soften(from, side) {
  const to = new Uint8ClampedArray(from.length).fill(255), line = side * 4;
  for (let y = 1; y < side - 1; y++) {
    for (let x = 1; x < side - 1; x++) {
      const i = y * line + x * 4, up = i - line, down = i + line;
      for (let c = 0; c < 3; c++) {
        to[i + c] = (from[up - 4 + c] + from[up + c] + from[up + 4 + c] + from[i - 4 + c] + from[i + c] + from[i + 4 + c] + from[down - 4 + c] + from[down + c] + from[down + 4 + c]) / 9;
      }
    }
  }
  return to;
}

let soft = false;   // xen kẽ: mã nhỏ ở xa thì khung nguyên đọc được, khung làm mượt thì không
onmessage = ({ data: { pixels, side } }) => {
  let text = null;
  soft = !soft;
  try {
    const image = new Uint8ClampedArray(pixels);
    text = jsQR(soft ? soften(image, side) : image, side, side, { inversionAttempts: 'dontInvert' })?.data || null;
  } catch { /* ảnh nhoè làm thư viện lỗi: coi như không thấy gì */ }
  postMessage(text);
};
