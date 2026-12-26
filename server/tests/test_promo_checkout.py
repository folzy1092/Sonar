"""Full application routes, isolated SQLite, temporary account and in-memory bank."""
import asyncio
from decimal import Decimal
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient
from sonar import payments, promotions, subs, web_sessions
from sonar.api import pay
from sonar.config import Settings, _payments
from sonar.db import now_ms
from sonar.web import create_app
from test_payments import FakePlatega, add_user

QUOTE = '/api/web/pay/promo/quote'
ORDERS = '/api/web/pay/promo/orders'
CALLBACK = '/api/pay/platega/callback'
ORIGIN = {'Origin': 'https://try-sonar.ru'}


@pytest.fixture
def fx(con, tmp_path):
    owner = add_user(con, 'anna')
    uid = add_user(con, 'boris', referred_by=owner)
    opts = Settings(data_dir=tmp_path, payments_enabled=True, promotions_enabled=True, promo_method_minimums={2:50})
    a = create_app(con, opts)
    bank = a.state.platega = FakePlatega()
    client = TestClient(a, base_url='https://try-sonar.ru')
    cookie = web_sessions.create(con, uid, 'Test')
    client.cookies.set('sonar_web', cookie)
    client.headers.update(ORIGIN)
    cid = promotions.create_campaign(con, dict(code='SYNTHETIC', label='Local test', kind='percent', value=10,
        total_limit=3, per_user_limit=1, starts_at=now_ms()-1, ends_at=now_ms()+1_000_000), 'unit-owner')
    promotions.set_status(con,cid,'active','unit-owner')
    fields = {'username':'boris', 'promo_code':'synthetic', 'plan':'ping','period':'1m','method':2,
              'agree':True, 'expected_amount':135,'request_id':str(uuid4())}
    return client,bank,fields,a


def start(fx):
    c,b,f,a=fx
    response=c.post(ORDERS,json=f)
    assert response.status_code==201,response.text
    return response.json()['order_id']


def notify(fx, status='CONFIRMED', fields=None, authenticated=False):
    c,b,f,a=fx
    data={'id':'tx-1','status':status,**(fields or {})}
    headers={'X-MerchantId':'m-1','X-Secret':'s-1'} if authenticated else {}
    return c.post(CALLBACK,json=data,headers=headers)


def test_contract(fx, con):
    c,b,f,a=fx
    q=c.post(QUOTE,json=f)
    assert q.status_code==200 and q.json()==dict(list_amount=150,amount=135,currency='RUB',discount=15)
    assert con.execute('SELECT count(*) FROM promo_reservations').fetchone()[0]==0
    assert c.get('/api/config').json()['promotions_enabled'] is True
    assert c.post(ORDERS,json={**f,'expected_amount':150}).status_code==409
    assert not b.created
    first=c.post(ORDERS,json=f)
    assert first.status_code==201,first.text
    assert b.created[0]['amount']==135 and len(b.created)==1
    assert c.post(ORDERS,json=f).json()==first.json() and len(b.created)==1
    assert c.post(ORDERS,json={**f,'period':'3m'}).status_code==409
    assert c.post('/api/pay/orders',json=f).status_code==400


def test_checkout_requires_own_web_session_and_enabled_method(fx):
    c,b,f,a=fx
    for updates in ({'username':'anna'},{'method':13},{'plan':payments.TEST_TOPUP_PLAN},{'period':'99m'}):
        assert c.post(QUOTE,json={**f,**updates}).status_code==400
    a.state.settings.promotions_enabled=False
    assert not c.get('/api/config').json()['promotions_enabled']
    assert c.post(ORDERS,json=f).status_code==400
    a.state.settings.promotions_enabled=True
    assert c.post(ORDERS,headers={'Origin':'https://elsewhere.invalid'},json=f).status_code==403
    c.cookies.clear()
    assert c.post(ORDERS,json=f).status_code==401 and not b.created


@pytest.mark.parametrize('which',['callback','reconcile'])
def test_discount_confirmation_and_replay(fx, con, which):
    c,b,f,a=fx
    oid=start(fx)
    a.state.settings.promotions_enabled=False  # existing receipt is honored independently of rollout
    b.states['tx-1']['status']='CONFIRMED'
    for _ in range(2):
        if which=='callback': assert notify(fx).status_code==200
        else: asyncio.run(pay.check_order(a.state,payments.get(con,oid)))
    assert promotions.reservation(con,oid)['state']=='used' and payments.get(con,oid).status=='paid'
    assert con.execute('SELECT count(*) FROM subscriptions WHERE user_id=?',('u_boris',)).fetchone()[0]==1
    assert payments.balance(con,'u_anna')==27
    b.states['tx-1']['status']='CHARGEBACKED'
    assert notify(fx,'CHARGEBACKED').status_code==200
    assert promotions.reservation(con,oid)['state']=='refunded' and payments.balance(con,'u_anna')==0
    assert not subs.effective(con,'u_boris')


@pytest.mark.parametrize('details,expected',[({},'pending'),({'amount':135},'pending'),
    ({'amount':Decimal('134.99'),'currency':'RUB'},'mismatch'),({'amount':135,'currency':'EUR'},'mismatch')])
def test_only_complete_exact_bank_receipt_can_grant(fx,con,details,expected):
    c,b,f,a=fx; oid=start(fx)
    b.states['tx-1'].update(status='CONFIRMED',paymentDetails=details)
    assert notify(fx,fields={'amount':135,'currency':'RUB'}).status_code in (200,503)
    assert payments.get(con,oid).status==expected and not subs.effective(con,'u_boris')
    assert payments.apply(con,oid,'CONFIRMED',135,'RUB')=='noop'  # no manual standalone credit for this lane


@pytest.mark.parametrize('patch',[{'id':'other-test-invoice'},{'payload':None},{'payload':'other-test-order'}])
def test_reference_must_match(fx,con,patch):
    c,b,f,a=fx; oid=start(fx)
    b.states['tx-1'].update(status='CONFIRMED',**patch)
    asyncio.run(pay.check_order(a.state,payments.get(con,oid)))
    assert payments.get(con,oid).status=='pending' and not subs.effective(con,'u_boris')


def test_late_money_never_autogrants_after_release(fx,con):
    c,b,f,a=fx; oid=start(fx)
    b.states['tx-1']['status']='CANCELED'
    assert notify(fx,'CANCELED').status_code==200
    assert promotions.reservation(con,oid)['state']=='released'
    b.states['tx-1']['status']='CONFIRMED'
    assert notify(fx).status_code==200
    assert payments.get(con,oid).status=='mismatch' and promotions.reservation(con,oid)['state']=='review'
    assert not subs.effective(con,'u_boris')


def test_floor_configuration_fails_closed(monkeypatch):
    opts=Settings(); monkeypatch.setenv('SONAR_PROMOTIONS_ENABLED','1')
    for bad in ['','2:0','2:10000,2:2','9:100','2:BAD','2:10001']:
        monkeypatch.setenv('SONAR_PROMO_METHOD_MINIMUMS',bad); _payments(opts)
        assert not opts.promotions_enabled and not opts.promo_method_minimums
    monkeypatch.setenv('SONAR_PROMO_METHOD_MINIMUMS','2:100,13:500'); _payments(opts)
    assert opts.promotions_enabled and opts.promo_method_minimums=={2:100,13:500}


def test_closed_campaign_honors_existing_invoice_and_clears_link(fx, con):
    c,b,f,a=fx; oid=start(fx)
    r=promotions.reservation(con,oid)
    promotions.set_status(con,r['campaign_id'],'archived','unit-owner')
    assert r['expires_at'] > promotions.get_campaign(con,r['campaign_id'])['ends_at']
    b.states['tx-1']['status']='CONFIRMED'
    assert notify(fx).is_success and payments.get(con,oid).status=='paid'
    assert promotions.reservation(con,oid)['checkout_url'] is None


def test_expired_before_cleanup_does_not_consume_slot_on_late_payment(fx,con):
    c,b,f,a=fx; oid=start(fx)
    con.execute('UPDATE promo_reservations SET expires_at=? WHERE order_id=?',(now_ms()-1,oid))
    b.states['tx-1']['status']='CONFIRMED'
    assert notify(fx).is_success
    r=promotions.reservation(con,oid)
    assert r['state']=='review' and r['consumes']==0 and not subs.effective(con,'u_boris')


def test_reload_recovers_same_private_invoice_without_extra_reservation(fx,con):
    c,b,f,a=fx; oid=start(fx)
    q=c.post(QUOTE,json=f).json()
    assert q['request_id']==f['request_id']
    assert c.post(ORDERS,json={**f,'request_id':q['request_id']}).json()['order_id']==oid
    assert c.get('/api/pay/orders/'+oid).status_code==200
    c.cookies.clear()
    c.cookies.set('sonar_web', web_sessions.create(con,'u_anna','test'))
    assert c.get('/api/pay/orders/'+oid).status_code==404
    c.cookies.clear()
    assert c.get('/api/pay/orders/'+oid).status_code==404 and len(b.created)==1


def test_lost_create_response_reconnect_and_closed_review(fx,con,monkeypatch):
    c,b,f,a=fx
    from sonar import promo_settlement as ps
    from sonar.platega import PlategaError
    original=b.create
    async def lost(**kw):
        await original(**kw)
        raise PlategaError('fake timeout')
    monkeypatch.setattr(b,'create',lost)
    assert c.post(ORDERS,json=f).status_code==502
    oid=con.execute('SELECT id FROM payments').fetchone()[0]
    assert payments.get(con,oid).provider_id is None
    assert c.post(ORDERS,json=f).status_code==409 and len(b.created)==1
    assert asyncio.run(ps.reconcile_unknown(a.state,oid,'other-id'))=='noop'
    b.states['tx-1']['status']='CONFIRMED'
    assert asyncio.run(ps.reconcile_unknown(a.state,oid,'tx-1'))=='paid'
    assert asyncio.run(ps.reconcile_unknown(a.state,oid,'tx-1'))=='noop'
    assert subs.effective(con,'u_boris')


def test_early_callback_during_create_does_not_reopen_paid_order(fx,con,monkeypatch):
    c,b,f,a=fx; original=b.create
    async def early(**kw):
        created=await original(**kw)
        b.states['tx-1']['status']='CONFIRMED'
        response=notify(fx,fields={'payload':kw['order_id']},authenticated=True)
        assert response.is_success
        return created
    monkeypatch.setattr(b,'create',early)
    r=c.post(ORDERS,json=f)
    oid=con.execute('SELECT id FROM payments').fetchone()[0]
    assert r.status_code==201 and r.json()['url']==a.state.settings.site_url+'/pay/?order='+oid
    assert c.post(ORDERS,json=f).json()==r.json()
    assert con.execute('SELECT status FROM payments').fetchone()[0]=='paid'
    assert subs.effective(con,'u_boris') and len(b.created)==1


def test_post_settlement_reconciliation_discovers_lost_refund(fx,con):
    c,b,f,a=fx; oid=start(fx)
    from sonar import promo_settlement as ps
    b.states['tx-1']['status']='CONFIRMED'
    assert notify(fx).is_success
    assert not ps.due_after_checkout(con,now_ms())
    next_day=now_ms()+86_400_010
    due=ps.due_after_checkout(con,next_day)
    assert [o.id for o in due]==[oid]
    b.states['tx-1']['status']='CHARGEBACKED'
    assert asyncio.run(pay.check_order(a.state,due[0]))=='chargeback'
    assert not subs.effective(con,'u_boris') and promotions.reservation(con,oid)['state']=='refunded'

@pytest.mark.parametrize('status', ['CANCELED','EXPIRED','FAILED'])
def test_verified_cancellation_closes_expired_pending_invoice(fx,con,status):
    c,b,f,a=fx; oid=start(fx)
    con.execute('UPDATE promo_reservations SET expires_at=? WHERE order_id=?',(now_ms()-1,oid))
    assert promotions.expire_reserved(con)==1
    b.states['tx-1']['status']=status
    assert asyncio.run(pay.check_order(a.state,payments.get(con,oid)))=='canceled'
    assert payments.get(con,oid).status=='canceled' and promotions.reservation(con,oid)['consumes']==0
    b.states['tx-1']['status']='CONFIRMED'
    assert notify(fx).is_success and payments.get(con,oid).status=='mismatch'
    assert not subs.effective(con,'u_boris')


def test_fee_is_not_treated_as_nominal_price(fx,con):
    c,b,f,a=fx
    campaign=con.execute('SELECT id FROM promo_campaigns').fetchone()[0]
    promotions.set_status(con,campaign,'paused','unit-owner')
    other=promotions.create_campaign(con,dict(code='OPAQUE10',label='Test exact nominal',kind='fixed',value=140,
        total_limit=2,per_user_limit=1,starts_at=now_ms()-1,ends_at=now_ms()+1_000_000),'unit-owner')
    promotions.set_status(con,other,'active','unit-owner')
    a.state.settings.promo_method_minimums={2:1}
    f.update(promo_code='OPAQUE10',expected_amount=10)
    oid=start(fx)
    assert b.created[0]['amount']==10
    b.states['tx-1'].update(status='CONFIRMED',paymentDetails={'amount':Decimal('10.10'),'currency':'RUB'})
    assert notify(fx).is_success
    assert payments.get(con,oid).status=='mismatch' and not subs.effective(con,'u_boris')


@pytest.mark.parametrize('status',['REFUNDED','CHARGEBACKED','PARTIALLY_REFUNDED'])
def test_refund_seen_first_after_expiry_goes_to_review(fx,con,status):
    c,b,f,a=fx; oid=start(fx)
    con.execute('UPDATE promo_reservations SET expires_at=? WHERE order_id=?',(now_ms()-1,oid))
    assert promotions.expire_reserved(con)==1
    b.states['tx-1']['status']=status
    assert asyncio.run(pay.check_order(a.state,payments.get(con,oid)))=='mismatch'
    r=promotions.reservation(con,oid)
    assert r['state']=='review' and r['consumes']==0 and not subs.effective(con,'u_boris')


def test_late_confirmed_callback_after_manual_close_notifies_without_grant(fx,con,monkeypatch):
    c,b,f,a=fx
    from sonar import pay_notify
    from sonar.platega import PlategaError
    original=b.create
    async def lost(**kw):
        await original(**kw)
        raise PlategaError('fake timeout')
    events=[]
    async def event(st,order,stage,outcome,**kw):
        events.append(outcome)
    monkeypatch.setattr(b,'create',lost)
    assert c.post(ORDERS,json=f).status_code==502
    oid=con.execute('SELECT id FROM payments').fetchone()[0]
    assert promotions.close_review(con,oid,'unit-owner','reconciled offline')
    monkeypatch.setattr(pay_notify,'payment_event',event)
    b.states['tx-1']['status']='CONFIRMED'
    assert notify(fx,fields={'payload':oid},authenticated=True).is_success
    assert 'late_confirmation' in events
    assert promotions.reservation(con,oid)['state']=='review_closed' and not subs.effective(con,'u_boris')


def test_checkout_response_at_reservation_expiry_keeps_reference_but_not_link(fx, con, monkeypatch):
    client, bank, fields, _ = fx
    create = bank.create

    async def delayed(**kwargs):
        result = await create(**kwargs)
        expiry = promotions.reservation(con, kwargs["order_id"])["expires_at"]
        monkeypatch.setattr(promotions, "now_ms", lambda: expiry)
        return result

    monkeypatch.setattr(bank, "create", delayed)
    response = client.post(ORDERS, json=fields)
    assert response.status_code == 409 and "url" not in response.json()
    oid = con.execute("SELECT id FROM payments").fetchone()[0]
    assert payments.get(con, oid).provider_id == "tx-1"
    r = promotions.reservation(con, oid)
    assert (r["state"], r["consumes"], r["checkout_url"]) == ("released", 0, None)
    assert client.post(ORDERS, json=fields).status_code == 409
    assert len(bank.created) == 1
    bank.states["tx-1"]["status"] = "CONFIRMED"
    assert notify(fx).is_success
    assert promotions.reservation(con, oid)["state"] == "review"
    assert not subs.effective(con, "u_boris")


@pytest.mark.parametrize("released", [False, True])
def test_dispute_before_promo_confirmation_requires_review_once(fx, con, released):
    client, bank, fields, app = fx
    oid = start(fx)
    receipt = bank.states["tx-1"]
    if released:
        receipt["status"] = "FAILED"
        assert asyncio.run(pay.check_order(app.state, payments.get(con, oid))) == "canceled"
    receipt["status"] = "CONFIRMED"
    for _ in range(2):
        assert notify(fx, "DISPUTED", authenticated=True).is_success
        assert payments.get(con, oid).status == "mismatch"
    asyncio.run(pay.check_order(app.state, payments.get(con, oid)))
    assert payments.get(con, oid).status == "mismatch"
    row = promotions.reservation(con, oid)
    assert row["state"] == "review" and row["consumes"] == int(not released)
    assert [e["action"] for e in promotions.history(con, row["campaign_id"])].count("review") == 1
    assert client.post(QUOTE, json=fields).is_success == released
    assert not subs.effective(con, "u_boris") and payments.balance(con, "u_anna") == 0


@pytest.mark.parametrize("event", ["REFUNDED", "PARTIALLY_REFUNDED", "CHARGEBACKED"])
def test_refunded_promo_keeps_personal_limit_on_replay(fx, con, event):
    _, bank, _, _ = fx
    oid = start(fx)
    receipt = bank.states["tx-1"]
    receipt["status"] = "CONFIRMED"
    assert notify(fx).is_success
    for status in (event, event, "CONFIRMED"):
        receipt["status"] = status
        assert notify(fx, status, authenticated=True).is_success
    row = promotions.reservation(con, oid)
    assert row["state"] == "refunded" and row["consumes"] == 1
    assert [e["action"] for e in promotions.history(con, row["campaign_id"])].count("refunded") == 1
    with pytest.raises(promotions.PromoError):
        promotions.quote(con, row["code"], "u_boris", "ping", "1m", 2, 150, 50)
    assert promotions.quote(con, row["code"], "u_anna", "ping", "1m", 2, 150, 50)["amount"] == 135
    assert not subs.effective(con, "u_boris") and payments.balance(con, "u_anna") == 0
