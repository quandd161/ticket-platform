// Chỉ tạo một suất diễn vé đứng đang mở bán, in {performanceId, gaInventoryId}. Cho script cần id trước khi tải bắt đầu.
import { createGaPerformance } from './lib/setup.js';
export const options = { vus: 1, iterations: 1 };
export function setup() { return createGaPerformance(__ENV.BASE_URL, parseInt(__ENV.CAPACITY || '1000000'), `setup-${Date.now()}`); }
export default function () {}
export function handleSummary(data) { return { stdout: `${JSON.stringify(data.setup_data)}\n` }; }
