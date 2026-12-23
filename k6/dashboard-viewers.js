// Ban tổ chức mở dashboard: mỗi người hỏi một lần mỗi giây. Chạy qua scripts/bench-dashboard.sh.
import http from 'k6/http';
import { sleep } from 'k6';

export const options = {
  scenarios: { watch: { executor: 'constant-vus', vus: parseInt(__ENV.VIEWERS || '10'), duration: `${__ENV.SECONDS || 15}s` } },
  summaryTrendStats: ['med', 'p(99)', 'max'],
};
export default function () {
  const res = http.get(`http://dashboard:8080/api/admin/dashboard/performances/${__ENV.PERF}`);
  sleep(Math.max(0, 1 - res.timings.duration / 1000));
}
export function handleSummary(data) {
  return { [`/results/${__ENV.OUT}`]: JSON.stringify({ ...data.metrics.http_req_duration.values, requests: data.metrics.http_reqs.values.count,
    failed: data.metrics.http_req_failed.values.passes }) };
}
