from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from threading import Barrier

import pytest

from sonar import gift_campaigns as g, subs
from sonar.db import connect, tx

START = 1798675200000
END = int(datetime(2027, 1, 10, 21, tzinfo=timezone.utc).timestamp() * 1000)


def user(con, uid, created=START-1, tg=None, banned=0):
    con.execute("INSERT INTO users(id,number,login,username,display_name,created_at,tg_id,banned) "
                "VALUES(?,(SELECT COALESCE(MAX(number),0)+1 FROM users),?,?,?,?,?,?)",
                (uid, uid, uid, uid, created, tg, banned))


def campaign(con, **changes):
    fields = dict(title="Sonar New Year 2027", code="NEWYEAR2027", days=30,
                  starts_at=START, ends_at=END, audience="all")
    fields.update(changes)
    return g.create_campaign(con, fields, "owner", START-100)


def register(con, uid, now, tg=None):
    with tx(con):
        user(con, uid, now, tg=tg)
        return g.grant_for_registration_locked(con, uid, now)


def test_active_and_queued_periods_and_ban_unchanged(con):
    user(con, "fresh", tg=7)
    user(con, "payer", tg=8)
    user(con, "banned", banned=1)
    user(con, "seat")
    paid = subs.grant(con, "payer", "fleet", 60, amount=570, source="pay", now=START-100)
    future = subs.grant(con, "payer", "echo", 30, amount=285, source="pay", now=START-100)
    con.execute("INSERT INTO sub_seats(member_id,owner_id,added_at) VALUES('seat','payer',?)", (START-100,))
    original = [dict(r) for r in con.execute("SELECT * FROM subscriptions WHERE id IN (?,?) ORDER BY id", (paid,future))]
    cid = campaign(con)
    assert g.preview(con, cid, START) == {"eligible_count": 4, "already_granted_count": 0}
    assert g.activate(con, cid, "owner", START) == 4
    assert g.activate(con, cid, "owner", START+1) == 0
    assert g.process_pending(con, START+2) == 0
    assert [dict(r) for r in con.execute("SELECT * FROM subscriptions WHERE id IN (?,?) ORDER BY id", (paid,future))] == original
    assert subs.active(con, "fresh", START).plan == "ping"
    assert subs.active(con, "seat", START).plan == "ping"
    assert subs.active(con, "payer", START).ends_at == original[-1]["ends_at"] + 30*subs.DAY_MS
    assert con.execute("SELECT banned FROM users WHERE id='banned'").fetchone()[0] == 1
    assert con.execute("SELECT COUNT(*) FROM payments").fetchone()[0] == 0
    assert g.get_campaign(con, cid, START)["grant_count"] == 4
    assert {r["notification_state"] for r in g.history(con, cid)} == {"pending", "skipped"}
    assert set(r[0] for r in con.execute("SELECT telegram_id FROM gift_campaign_notifications WHERE status='pending'")) == {7,8}
    assert all(r["ends_at"]-r["starts_at"] == 30*subs.DAY_MS for r in g.history(con,cid))
    subs.revoke(con, "fresh", START+3)
    with tx(con):
        assert g.grant_for_registration_locked(con, "fresh", START+4) == 0
    assert g.get_campaign(con,cid,START+4)["grant_count"] == 4


def test_registration_boundary_stop_and_duplicate_campaign(con):
    cid = campaign(con)
    with pytest.raises(ValueError,match="campaign_exists"):
        campaign(con,title="  SONAR   new year 2027 ",code="another")
    with pytest.raises(ValueError,match="campaign_exists"):
        campaign(con,title="another",code="newyear2027")
    assert register(con,"before",START-1) == 0
    assert g.activate(con,cid,"owner",START) == 1
    assert register(con,"last",END-1) == 1
    with tx(con):
        assert g.grant_for_registration_locked(con,"last",END-1) == 0
    assert register(con,"late",END) == 0
    assert g.get_campaign(con,cid,END)["status"] == "expired"
    assert g.process_pending(con,END+1) == 0
    assert g.get_campaign(con,cid,END)["grant_count"] == 2
    cid2 = campaign(con, title="second", code="second")
    g.activate(con,cid2,"owner",START)
    assert g.stop(con,cid2,"owner",START+5) == 1
    assert g.stop(con,cid2,"owner",START+5) == 0
    assert register(con,"stopped",START+6) == 0 # expired campaign cannot revive after clock rollback
    assert con.execute("SELECT count(*) FROM gift_campaign_grants WHERE campaign_id=? AND user_id='stopped'",(cid2,)).fetchone()[0] == 0
    with pytest.raises(ValueError,match="campaign_not_draft"):
        g.activate(con,cid2,"owner",START+6)


def test_future_pending_and_reopen(tmp_path):
    path = tmp_path / "gift.db"
    con = connect(path)
    for i in range(7):
        user(con,"before"+str(i))
    cid = campaign(con)
    assert g.activate(con,cid,"owner",START-50) == 0
    assert g.get_campaign(con,cid,START-1)["status"] == "scheduled"
    assert g.process_pending(con,START-1,limit=3) == 0
    assert register(con,"new",START) == 1
    assert g.process_pending(con,START,limit=3) == 3
    con.close()
    con=connect(path)
    assert g.process_pending(con,START+1,limit=3) == 3
    assert g.process_pending(con,START+1,limit=3) == 1
    assert g.process_pending(con,START+1,limit=3) == 0
    assert g.get_campaign(con,cid,START+1)["grant_count"] == 8
    con.close()


def test_new_only_existing_only(con):
    user(con,"old")
    existing = campaign(con,title="existing",code="existing",audience="existing")
    new = campaign(con,title="new",code="new",audience="new")
    assert g.activate(con,existing,"owner",START) == 1
    assert g.activate(con,new,"owner",START) == 0
    assert register(con,"new",START+1) == 1
    assert [r["user_id"] for r in g.history(con,existing)] == ["old"]
    assert [r["user_id"] for r in g.history(con,new)] == ["new"]


def test_rollback_and_account_deletion(con):
    cid = campaign(con)
    g.activate(con,cid,"owner",START)
    with pytest.raises(RuntimeError):
        with tx(con):
            user(con,"rollback",START+1,tg=1)
            assert g.grant_for_registration_locked(con,"rollback",START+1)==1
            raise RuntimeError("crash")
    assert g.get_campaign(con,cid,START+2)["grant_count"] == 0
    assert register(con,"removed",START+3,tg=1) == 1
    con.execute("DELETE FROM users WHERE id='removed'")
    assert g.get_campaign(con,cid,START+4)["grant_count"] == 1
    assert g.history(con,cid)[0]["user_id"] is None
    assert g.history(con,cid)[0]["subscription_id"] is None
    assert con.execute("SELECT count(*) FROM gift_campaign_notifications").fetchone()[0] == 0
    assert register(con,"new-account",START+4,tg=1)==1


def test_concurrent_activation(tmp_path):
    path = tmp_path / "gift.db"
    con=connect(path)
    user(con,"one")
    cid=campaign(con)
    barrier=Barrier(2)
    def run():
        local=connect(path)
        barrier.wait()
        try:
            return g.activate(local,cid,"owner",START)
        finally:
            local.close()
    with ThreadPoolExecutor(max_workers=2) as pool:
        assert sorted(pool.map(lambda _:run(), range(2))) == [0,1]
    assert con.execute("SELECT COUNT(*) FROM subscriptions").fetchone()[0]==1
    assert g.get_campaign(con,cid,START)["grant_count"]==1
    con.close()


def test_exact_existing_snapshot_same_millisecond(con,monkeypatch):
    monkeypatch.setattr(g,"MAX_IMMEDIATE",1)
    user(con,"existing1",START)
    user(con,"existing2",START)
    cid=campaign(con,audience="existing")
    assert g.activate(con,cid,"owner",START)==1
    assert register(con,"same-ms",START)==0
    assert g.process_pending(con,START,limit=10)==1
    assert {r["user_id"] for r in g.history(con,cid)} == {"existing1","existing2"}
    new=campaign(con,title="new",code="new",audience="new")
    g.activate(con,new,"owner",START)
    with tx(con):
        assert g.grant_for_registration_locked(con,"same-ms",START)==0
    assert register(con,"new-same-ms",START)==1
    assert {r["user_id"] for r in g.history(con,new)} == {"new-same-ms"}


def test_scheduled_existing_exact_boundary_and_expired_backfill(con):
    user(con,"before",START-1)
    cid=campaign(con,audience="existing")
    g.activate(con,cid,"owner",START-50)
    assert register(con,"same-ms",START)==0
    assert g.process_pending(con,START+1)==1
    assert [r["user_id"] for r in g.history(con,cid)] == ["before"]
    second=campaign(con,title="second",code="second")
    g.activate(con,second,"owner",START-50)
    assert g.process_pending(con,END)==0
    assert g.get_campaign(con,second,END)["backfill_complete"]==0
    assert g.get_campaign(con,second,END)["status"]=="expired"
    assert g.process_pending(con,START+1)==0
    assert register(con,"rollback",START+2)==0


@pytest.mark.parametrize("changes", [{"days":True},{"days":0},{"days":3661},{"starts_at":END},
                                     {"ends_at":START-100},{"audience":"other"},{"code":"invalid code"}])
def test_bad_fields(con,changes):
    with pytest.raises(ValueError,match="invalid_fields"):
        campaign(con,**changes)
