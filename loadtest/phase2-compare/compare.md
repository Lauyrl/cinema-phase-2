# So sánh Load Test Phase 2

| Kịch bản | Baseline (Lần 1 / Lần 2) | Phase 2 (Lần 1 / Lần 2) | Ghi chú |
|---|---:|---:|---|
| `account` | 1,200 / 1,200 it/s | 800 / 1,200 it/s | Phase 2 lần 1 rớt mức 1,200 vì trượt ngưỡng 21.9 ms |
| `browse` | 400 / 400 it/s | 400 / 400 it/s | Mức 600 bị nghẽn bởi CPU của k6 (93-94%) |
| `book` | 50 / none | 75 / 75 it/s | Nhanh hơn dù có thêm ghi `payment_transaction` (`iowait` 19.4% ở mức 100) |
| `contention` | 200 / 400 it/s | 800 / 800 it/s | Cao hơn 2x-4x |
| `race` | 200 / 300 it/s | 600 / 600 it/s | Cao hơn 2x-3x |

## Ghi chú

- Account: để đạt một mức tải, 95% request phải phản hồi dưới 200 ms (`p95 <= 200 ms`). Ở mức 1,200 it/s, Phase 2 lần 1 có `p95` = 221.9 ms (vượt ngưỡng 21.9 ms do dao động CPU trên VM Kaggle + overhead tracing/log của Phase 2), nên bị tụt về mức trước đó là 800 it/s; Lần 2 vẫn đạt 1,200 it/s (`p95` = 126.9 ms)
- Browse & booking: `select ... from seat where auditorium_id=$1` (là query SQL tốn thời gian nhất ở `browse` và `book` theo [docs/loadtest-baseline.md](../../docs/loadtest-baseline.md)) không còn xuất hiện trong top SQL
- Contention & race: cả 2 lần chạy đều đạt 800 it/s với `contention` và 600 it/s với `race`, nhờ các index ở `V11`/`V15` kết hợp với `auditoriumCache`
- `browse` vẫn ở 400 it/s vì k6 dùng hết 1 core CPU ở mức 600 it/s

![So sánh throughput trung bình giữa Baseline và Phase 2](summary.png)
Số liệu baseline lấy từ [docs/loadtest-baseline.md](../../docs/loadtest-baseline.md) (biểu đồ baseline: [docs/loadtest/summary.png](../../docs/loadtest/summary.png)).
