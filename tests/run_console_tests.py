import os
from concurrent.futures import ThreadPoolExecutor
import json
from datetime import date
from pathlib import Path
import subprocess
from uuid import uuid4

ROOT = Path(__file__).resolve().parents[1]
JAVA_DIR = ROOT / "src" / "java"
JAVA = os.environ.get("KT4_JAVA", "java")
PSQL = os.environ.get("KT4_PSQL", "psql")
CLASSPATH = os.environ.get("KT4_CLASSPATH", os.pathsep.join(("out", "lib/*")))


class Scenario:
    def __init__(self, schema):
        self.schema = schema
        self.env = {
            **os.environ,
            "PGDATABASE": os.environ["KT4_TEST_DATABASE"],
            "PGCLIENTENCODING": "UTF8",
            "WHOLESALE_SCHEMA": schema,
        }
        self.psql("-c", f"CREATE SCHEMA {schema}")

    def setup(self):
        self.psql("--single-transaction", "-c", f"SET search_path TO {self.schema}",
                  "-f", str(ROOT / "db/schema.sql"), "-f", str(ROOT / "db/seed.sql"))

    def close(self):
        self.psql("-c", f"DROP SCHEMA {self.schema} CASCADE")

    def psql(self, *args, error=None):
        proc = subprocess.run(
            [PSQL, "-XAtq", "-v", "ON_ERROR_STOP=1", "-v", "VERBOSITY=verbose", *args],
            env=self.env, cwd=JAVA_DIR, text=True, encoding="utf-8", errors="replace",
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=30,
        )
        if error is None:
            assert proc.returncode == 0, (args, proc.stderr)
        else:
            assert proc.returncode != 0 and error in proc.stderr, (args, proc.stderr)
        return proc.stdout.strip()

    def call(self, role, *lines, code=0):
        proc = subprocess.run(
            [JAVA, "-XX:-UsePerfData", "-cp",
             CLASSPATH, "wholesale.Main", role],
            cwd=JAVA_DIR,
            env=self.env,
            input="".join(f"{line}\n" for line in lines), text=True, encoding="utf-8",
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=30,
        )
        assert proc.returncode == code, (proc.returncode, proc.stderr, proc.stdout)
        return proc.stdout + proc.stderr

    def sql(self, query):
        wrapper = f"SELECT coalesce(json_agg(result), '[]'::json) FROM ({query}) result"
        data = self.psql("-c", f"SET search_path TO {self.schema}", "-c", wrapper)
        return [tuple(row.values()) for row in json.loads(data)]

    def execute(self, query, error=None):
        self.psql("-c", f"SET search_path TO {self.schema}", "-c", query, error=error)

    def order(self, lines, client=1, mode=1):
        return self.call("client", client, "n", *lines, "", mode, "y", "0")

    def status(self, order=1):
        return self.sql(f"SELECT status, reserved FROM customer_order WHERE order_id={order}")[0]

    def stock(self):
        return self.sql("SELECT lot_id, qty, reserved_qty FROM stock_balance WHERE product_id=101 ORDER BY lot_id")

    def picks(self, order=1):
        return self.sql(f"SELECT lot_id,qty FROM order_pick WHERE order_id={order} ORDER BY line_no")

    def sell(self):
        return self.call("sales", "1", "y", "0")

    def prepare(self):
        self.sell()
        return self.call("warehouse", "1", "y", "1", "y", "0")


def verified(output, phrase):
    assert phrase in output, output
    return phrase


def case01(s):
    phrase = verified(s.order(["101 25"]), "Сформирован заказ №1, сумма 237,500.00 руб.")
    assert s.status() == ("на проверке в отделе продаж", False)
    rows = s.sql("SELECT product_id, qty, price_cents FROM order_item")
    assert rows == [(101, 25, 950000)], rows
    return f'«{phrase}» БД: позиция {rows[0]}, статус SALES_CHECK'


def case02(s):
    phrase = verified(s.order(["101 36"]), "Создание заказа отменено.")
    assert s.sql("SELECT count(*) FROM customer_order") == [(0,)]
    assert s.stock() == [(1, 20, 0), (2, 15, 0)]
    return f'«{phrase}» БД: 0 заказов, остатки 20 и 15'


def case03(s):
    out = s.order(["", "101 0", "999 1", "101 35"])
    for phrase in ("Добавьте хотя бы одну позицию.", "Количество должно быть больше нуля.",
                   "Товара с ID 999 нет в списке.", "Сформирован заказ №1"):
        verified(out, phrase)
    assert s.sql("SELECT qty FROM order_item") == [(35,)]
    return 'Консоль отклонила пустой ввод, 0 и ID 999. БД: одна позиция с количеством 35'


def case04(s):
    s.order(["101 25"])
    verified(s.sell(), "Корректность данных подтверждена")
    verified(s.call("warehouse", "1", "y", "0"), "Сформирована партия: 2 строк отбора")
    picks = s.picks()
    assert picks == [(1, 20), (2, 5)], picks
    assert s.stock() == [(1, 20, 20), (2, 15, 5)]
    return f'БД: отбор (партия, шт.) {picks}, резерв 20 и 5, физические остатки 20 и 15'


def case05(s):
    s.order(["101 25"])
    s.order(["101 20"])
    s.call("sales", "1", "y", "1", "y", "0")
    s.call("warehouse", "1", "y", "1", "y", "0")  # order 1 reserved and made ready
    out = s.call("warehouse", "2", "y", "0")
    phrase = verified(out, "Не удалось собрать заказ: товар зарезервирован под другие заказы.")
    assert "Сформирована партия:" not in out
    assert s.picks(2) == [] and s.status(2) == ("склад получил информацию о заказе", False)
    assert s.stock() == [(1, 20, 20), (2, 15, 5)]
    return f'«{phrase}» БД: заказ 2 без строк отбора и резерва'


def case06(s):
    s.order(["103 100"])
    s.sell()
    s.call("warehouse", "1", "y", "0")
    picks = s.picks()
    assert picks == [(5, 60), (4, 40)], picks
    assert s.sql("SELECT available_qty FROM stock_balance WHERE product_id=103 ORDER BY lot_id") == [(0,), (0,)]
    return f'БД: отбор {picks}, свободный остаток обеих партий 0'


def case07(s):
    s.order(["101 25"])
    s.prepare()
    assert s.sql("SELECT lot_id,qty FROM shipment_line ORDER BY line_no") == [(1, 20), (2, 5)]
    assert s.sql("SELECT read FROM message") == [(False,)]
    notice = "Заказ №1 собран и готов к выдаче на складе."
    verified(s.call("client", "1", "0"), notice)
    assert s.sql("SELECT read FROM message") == [(True,)]
    assert notice not in s.call("client", "1", "0")
    return 'БД: одна отгрузка с двумя строками, признак чтения изменился с false на true. После перезапуска повторного уведомления нет'


def case08(s):
    s.order(["101 25"])
    s.prepare()
    verified(s.call("warehouse", "1", "n", "y", "0"), "Складские остатки обновлены")
    verified(s.call("warehouse", "o", "0"), "заказ получен")
    assert s.status() == ("заказ получен", False)
    assert s.stock() == [(1, 0, 0), (2, 10, 0)]
    return 'После перезапуска статус «заказ получен». БД: остатки 0 и 10, резерв 0'


def case09(s):
    s.order(["101 25"])
    s.prepare()
    out = s.call("warehouse", "1", "y", "1", "y", "0")
    verified(out, "Заказ расформирован")
    assert s.status() == ("заказ не получен", False)
    assert s.stock() == [(1, 20, 0), (2, 15, 0)]
    return 'БД: «заказ не получен», резерв 0, физические остатки 20 и 15'


def case10(s):
    s.order(["101 1"], client=2, mode=2)
    verified(s.sell(), "Заказ не подтверждён")
    assert s.status() == ("на проверке в отделе продаж", False)
    s.call("sales", "1", "n", "Укажите адрес", "0")
    assert s.status() == ("ожидает уточнения данных от клиента", False)
    address = "Москва, ул. О'Брайена, 9"
    verified(s.call("client", "2", "1", "", address, "0"), "Данные отправлены в отдел продаж")
    assert s.sql("SELECT address FROM client WHERE client_id=2") == [(address,)]
    s.sell()
    assert s.status() == ("склад получил информацию о заказе", False)
    return 'Отказ без адреса, затем уточнение. БД сохранила адрес с апострофом, заказ принят складом'


def delivery(s, accept):
    s.order(["101 5"], mode=2)
    s.prepare()
    today = date.today().isoformat()
    verified(s.call("client", "1", "1", today, "0"), "согласована дата доставки")
    assert s.sql("SELECT planned_date,status FROM delivery") == [(today, "запланирована")]
    s.call("delivery", "1", "y", "1", "y", "0")
    s.call("client", "1", "1", accept, "0")


def case11(s):
    delivery(s, "y")
    verified(s.call("delivery", "1", "y", "0"), "Факт доставки зафиксирован")
    assert s.status() == ("заказ выполнен", False)
    assert s.sql("SELECT status FROM delivery") == [("доставлена",)]
    assert s.stock() == [(1, 15, 0), (2, 15, 0)]
    return 'БД: заказ выполнен, доставка завершена, остатки 15 и 15, резерв 0'


def case12(s):
    delivery(s, "n")
    verified(s.call("delivery", "1", "y", "1", "y", "0"), "Товар возвращён на склад")
    assert s.status() == ("заказ отменён", False)
    assert s.sql("SELECT status FROM delivery") == [("отклонена клиентом",)]
    assert s.stock() == [(1, 20, 0), (2, 15, 0)]
    return 'БД: «заказ отменён», доставка отклонена, остатки 20 и 15, резерв 0'


def case13(s):
    s.order(["101 25"])
    s.prepare()
    history = s.sql("SELECT count(*) FROM order_history")
    s.execute("""CREATE FUNCTION test_fail() RETURNS trigger LANGUAGE plpgsql AS $$
                 BEGIN RAISE EXCEPTION 'KT4 controlled failure'; END; $$;
                 CREATE TRIGGER test_fail BEFORE INSERT ON order_history
                 FOR EACH ROW EXECUTE FUNCTION test_fail()""")
    out = s.call("warehouse", "1", "n", "y", "0", code=2)
    verified(out, "KT4 controlled failure")
    assert "Складские остатки обновлены" not in out and "Заказ выдан клиенту со склада" not in out
    assert s.status() == ("готов к выдаче (самовывоз)", True)
    assert s.stock() == [(1, 20, 20), (2, 15, 5)]
    assert s.sql("SELECT count(*) FROM order_history") == history
    s.execute("DROP TRIGGER test_fail ON order_history")
    verified(s.call("warehouse", "1", "n", "y", "0"), "Складские остатки обновлены")
    assert s.status() == ("заказ получен", False)
    assert s.stock() == [(1, 0, 0), (2, 10, 0)]
    return 'При искусственном сбое код 2, статус, остатки, резерв и журнал прежние. Повтор завершил выдачу'


def case14(s):
    s.execute("UPDATE stock_lot SET qty=-1 WHERE lot_id=1", error="23514")
    s.execute("UPDATE stock_lot SET product_id=999 WHERE lot_id=1", error="23503")
    assert s.stock() == [(1, 20, 0), (2, 15, 0)]
    return 'CHECK и FK отклонили отрицательный остаток и неизвестный товар. Исходные данные сохранены'


def case15(s):
    out = s.order(["101 9223372036854775807", "101 1"])
    verified(out, "Суммарное количество слишком велико.")
    verified(out, "Создание заказа отменено.")
    assert s.sql("SELECT count(*) FROM customer_order") == [(0,)]
    return 'Переполнение объяснено в консоли. Заказ сверх остатка отклонён, заказов в БД 0'


def case16(s):
    s.order(["101 25"])
    s.order(["101 20"])
    s.call("sales", "1", "y", "1", "y", "0")
    with ThreadPoolExecutor(max_workers=2) as workers:
        first = workers.submit(s.call, "warehouse", "1", "y", "0")
        second = workers.submit(s.call, "warehouse", "2", "y", "0")
        outputs = (first.result(), second.result())
    assert sum("Сформирована партия:" in out for out in outputs) == 1, outputs
    assert sum("Не удалось собрать заказ:" in out for out in outputs) == 1, outputs
    reservations = s.sql("SELECT order_id, reserved FROM customer_order ORDER BY order_id")
    assert sum(active for _, active in reservations) == 1
    assert s.sql("SELECT min(available_qty) FROM stock_balance")[0][0] >= 0
    return 'Два процесса запустили комплектацию одновременно. Один резерв принят, второй отклонён'


def main():
    if not os.environ.get("KT4_TEST_DATABASE"):
        raise SystemExit("Укажите отдельную базу в KT4_TEST_DATABASE.")
    cases = (case01, case02, case03, case04, case05, case06, case07, case08,
             case09, case10, case11, case12, case13, case14, case15, case16)
    for index, case in enumerate(cases, 1):
        scenario = Scenario(f"kt4_test_{uuid4().hex}")
        try:
            scenario.setup()
            facts = case(scenario)
            assert scenario.sql("SELECT count(*) FROM stock_balance WHERE available_qty < 0") == [(0,)]
            assert scenario.sql("SELECT count(*) FROM information_schema.tables "
                                "WHERE table_schema=current_schema() AND table_type='BASE TABLE'") == [(11,)]
        finally:
            scenario.close()
        print(f"T-{index:02} PASS — {facts}", flush=True)


if __name__ == "__main__":
    main()
