"""python3 -B infra/watchdog/watchdog_test.py"""
import unittest
from unittest import mock

import watchdog
from watchdog import CHAIN_AFTER, DEAD_AFTER, REPEAT_AFTER, RETRY_AFTER, Watch, beats

UP = {"prometheus": True, "alertmanager": True}


class WatchTest(unittest.TestCase):
    def setUp(self):
        self.now, self.watch, self.mail, self.smtp, self.beating = 1000, Watch(1000), [], True, True

    def run_for(self, seconds, **down):
        """Mỗi vòng 5 giây, như thật. Nhịp chỉ tới khi cả hai bên cùng sống."""
        for _ in range(0, seconds, 5):
            self.now += 5
            alive = UP | {n: False for n in down}
            if all(alive.values()) and self.beating:
                self.watch.beat(self.now)
            self.watch.tick(self.now, alive)
            letter = self.watch.letter(self.now)
            if letter:
                self.watch.sent(self.now, self.smtp)
                if self.smtp:
                    self.mail.append(letter[0])

    def test_quiet_while_all_is_well(self):
        self.run_for(7200)
        self.assertEqual([], self.mail)

    def test_a_restart_is_not_a_death(self):
        self.run_for(60)
        self.run_for(DEAD_AFTER - 5, prometheus=1)
        self.run_for(600)
        self.assertEqual([], self.mail)

    def test_each_death_is_told_once_then_repeated_and_closed(self):
        self.run_for(DEAD_AFTER + 10, prometheus=1)
        self.assertEqual(1, len(self.mail))
        self.assertIn("Prometheus đã chết", self.mail[0])
        self.run_for(REPEAT_AFTER - 60, prometheus=1)
        self.assertEqual(1, len(self.mail))   # không báo thêm là "đường bị đứt"
        self.run_for(120, prometheus=1)
        self.assertEqual(2, len(self.mail))
        self.run_for(600)
        self.assertEqual(3, len(self.mail))
        self.assertIn("[đã hết]", self.mail[2])

    def test_the_second_one_dying_is_news(self):
        self.run_for(60, alertmanager=1)
        self.run_for(60, alertmanager=1, prometheus=1)
        self.assertEqual(2, len(self.mail))
        self.assertIn("Alertmanager đã chết", self.mail[0])

    def test_both_alive_but_alerts_do_not_arrive(self):
        self.beating = False
        self.run_for(CHAIN_AFTER - 10)
        self.assertEqual([], self.mail)
        self.run_for(30)
        self.assertEqual(1, len(self.mail))
        self.assertIn("không đi hết đường", self.mail[0])

    def test_mail_that_cannot_be_sent_is_tried_again(self):
        self.smtp = False
        self.run_for(300, prometheus=1)
        self.assertEqual([], self.mail)
        self.smtp = True
        self.run_for(RETRY_AFTER + 5, prometheus=1)
        self.assertEqual(1, len(self.mail))

    def test_a_laptop_waking_up_is_not_an_outage(self):
        self.run_for(60)
        self.now += 8 * 3600
        self.run_for(DEAD_AFTER - 5, prometheus=1, alertmanager=1)   # mạng của Docker cũng vừa dậy
        self.run_for(300)
        self.assertEqual([], self.mail)

    def test_only_a_firing_watchdog_counts(self):
        def alert(name, status, at):
            return {"labels": {"alertname": name}, "status": status, "annotations": {"at": at}}
        self.assertEqual([5.0], beats({"alerts": [alert("Watchdog", "firing", "5"), alert("Watchdog", "resolved", "9"), alert("AppDown", "firing", "9")]}))

    def test_an_old_beat_repeated_by_alertmanager_does_not_count(self):
        self.run_for(60)
        old, self.beating = self.now, False
        for _ in range(60):
            self.watch.beat(old)
            self.run_for(5)
        self.assertEqual(1, len(self.mail))

    def test_one_working_channel_is_enough(self):
        def go(mail, chat, url="http://chat/x"):
            with mock.patch.dict("os.environ", {"ALERT_CHAT_URL": url}), mock.patch("builtins.print"), \
                    mock.patch.object(watchdog, "send_mail", side_effect=mail) as m, mock.patch.object(watchdog, "send_chat", side_effect=chat) as c:
                return watchdog.send("a", "b"), m.call_count, c.call_count
        down = OSError("down")
        self.assertEqual((True, 1, 1), go(None, None))
        self.assertEqual((True, 1, 1), go(down, None))
        self.assertEqual((True, 1, 1), go(None, down))
        self.assertEqual((False, 1, 1), go(down, down))
        self.assertEqual((False, 1, 0), go(down, None, url=""))   # không đặt thì chỉ có thư


if __name__ == "__main__":
    unittest.main()
