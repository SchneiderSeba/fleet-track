"""Work-hour lifecycle, audit, duplicate calls and organization isolation."""
from phone_gps import api, expect_status, EMAIL, PASSWORD, DRIVER_EMAIL, DRIVER_PASSWORD
import os
import uuid
import datetime as dt
from concurrent.futures import ThreadPoolExecutor

def test_work_hours():
    admin=api('/login',{'email':EMAIL,'password':PASSWORD})['token']
    email=f'work-{uuid.uuid4()}@fleettrack.local'
    api('/admin/users/new',{'email':email,'password':'work-test-password','role':'DRIVER'},admin,method='PUT')
    driver=api('/login',{'email':email,'password':'work-test-password'})['token']
    other=api('/login',{'email':DRIVER_EMAIL,'password':DRIVER_PASSWORD})['token']
    key=str(uuid.uuid4())
    with ThreadPoolExecutor(max_workers=2) as pool:
        starts=list(pool.map(lambda _:api('/phone/work-hours/start',{'id':key},driver),range(2)))
    assert starts[0]['id']==starts[1]['id']==key
    started = starts[0]
    assert set(started) == {"id","organization_id","user_id","started_at","ended_at","closure_received_at",
        "gps_permission_denied","reviewed_at","reviewed_by","paid_at","paid_by","payment_reference"}
    assert starts[0] == starts[1] and started["ended_at"] is None and started["paid_at"] is None
    path=f'/phone/work-hours/{key}'
    api(path+'/pulse',{},driver)
    expect_status(404,path+'/gps-permission-denied',{},other)
    api(path+'/gps-permission-denied',{},driver)
    assert api('/phone/work-hours',token=driver)[0]['gps_permission_denied']
    review=f'/admin/work-hours/{key}/review'
    payment=f'/admin/work-hours/{key}/payment'
    expect_status(403,review,{},driver)
    expect_status(404,path+'/stop',{'endedAt':dt.datetime.now(dt.timezone.utc).isoformat()},other)
    expect_status(403,f'/admin/work-hours/{key}',{},driver,method='PUT')
    expect_status(403,'/phone/work-hours',token=admin)
    assert all(s['id']!=key for s in api('/phone/work-hours',token=other))
    end=dt.datetime.now(dt.timezone.utc).isoformat()
    api(path+'/stop',{'endedAt':end},driver)
    api(path+'/stop',{'endedAt':end},driver)
    row=api('/phone/work-hours',token=driver)[0]
    assert row['ended_at'] and row['seconds']>=0
    assert row['declared_ended_at'] and row['closure_received_at']
    assert row['reviewed_at'] is None and row['paid_at'] is None
    original={'startedAt':row['started_at'],'endedAt':row['ended_at']}
    expect_status(409,payment,{'reviewedAt':row['ended_at'],'reference':'test receipt'},admin)
    api(review,original,admin)
    previous_review=api('/phone/work-hours',token=driver)[0]['reviewed_at']
    change={'startedAt':(dt.datetime.now(dt.timezone.utc)-dt.timedelta(hours=1)).isoformat(),'endedAt':end,'reason':'Verified missing start with driver'}
    api(f'/admin/work-hours/{key}',change,admin,method='PUT')
    row=api('/phone/work-hours',token=driver)[0]
    assert row['seconds']>=3599 and len(row['corrections'])==1 and row['interruptions']
    assert row['corrections'][0]['reason']==change['reason']
    assert row['declared_started_at']!=row['started_at'] and row['reviewed_at'] is None
    expect_status(409,review,original,admin)
    new={'startedAt':row['started_at'],'endedAt':row['ended_at']}
    api(review,new,admin)
    reviewed=api('/phone/work-hours',token=driver)[0]['reviewed_at']
    assert reviewed and reviewed != previous_review
    expect_status(409,payment,{'reviewedAt':previous_review,'reference':'stale payment'},admin)
    receipt={'reviewedAt':reviewed,'reference':'test payment #1'}
    api(payment,receipt,admin)
    first_paid=api('/phone/work-hours',token=driver)[0]['paid_at']
    api(payment,receipt,admin)
    paid=api('/phone/work-hours',token=driver)[0]
    assert first_paid and paid['paid_at']==first_paid and paid['payment_reference']=='test payment #1'
    expect_status(409,payment,{**receipt,'reference':'another reference'},admin)
    expect_status(409,f'/admin/work-hours/{key}',change,admin,method='PUT')
    expect_status(404,f'/admin/work-hours/{uuid.uuid4()}',change,admin,method='PUT')
    expect_status(400,f'/admin/work-hours/{key}',{**change,'reason':' '},admin,method='PUT')
    if os.getenv('FLEET_TEST_CROSS_ORG'):
        external=api('/login',{'email':'external-admin@fleettrack.local','password':PASSWORD})['token']
        assert all(s['id']!=key for s in api('/admin/work-hours',token=external))
        expect_status(404,f'/admin/work-hours/{key}',change,external,method='PUT')
        expect_status(404,review,new,external)
        expect_status(404,payment,receipt,external)
    # Closed start request replay must not silently open another shift.
    assert api('/phone/work-hours/start',{'id':key},driver)['ended_at']
    next_id=str(uuid.uuid4())
    api('/phone/work-hours/start',{'id':next_id},driver)
    user=next(u for u in api('/admin/users',token=admin) if u['email']==email)
    expect_status(409,f"/admin/users/{user['id']}",{'email':email,'role':'ADMIN','accountRevision':user['account_revision']},admin,method='PUT')
    expect_status(409,f'/admin/work-hours/{next_id}',change,admin,method='PUT')
    api(f'/phone/work-hours/{next_id}/stop',{'endedAt':dt.datetime.now(dt.timezone.utc).isoformat(),
        'gpsPermissionDenied':True},driver)
    assert api('/phone/work-hours',token=driver)[0]['gps_permission_denied']
    print('Work hours passed: concurrent start, duplicate stop, isolation, audit and interruption visibility.')

if __name__=='__main__': test_work_hours()
