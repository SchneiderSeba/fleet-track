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
    path=f'/phone/work-hours/{key}'
    api(path+'/pulse',{},driver)
    expect_status(404,path+'/stop',{'endedAt':dt.datetime.now(dt.timezone.utc).isoformat()},other)
    expect_status(403,f'/admin/work-hours/{key}',{},driver,method='PUT')
    expect_status(403,'/phone/work-hours',token=admin)
    assert all(s['id']!=key for s in api('/phone/work-hours',token=other))
    end=dt.datetime.now(dt.timezone.utc).isoformat()
    api(path+'/stop',{'endedAt':end},driver)
    api(path+'/stop',{'endedAt':end},driver)
    row=api('/phone/work-hours',token=driver)[0]
    assert row['ended_at'] and row['seconds']>=0
    change={'startedAt':(dt.datetime.now(dt.timezone.utc)-dt.timedelta(hours=1)).isoformat(),'endedAt':end,'reason':'Verified missing start with driver'}
    api(f'/admin/work-hours/{key}',change,admin,method='PUT')
    row=api('/phone/work-hours',token=driver)[0]
    assert row['seconds']>=3599 and len(row['corrections'])==1 and row['interruptions']
    assert row['corrections'][0]['reason']==change['reason']
    expect_status(404,f'/admin/work-hours/{uuid.uuid4()}',change,admin,method='PUT')
    expect_status(400,f'/admin/work-hours/{key}',{**change,'reason':' '},admin,method='PUT')
    if os.getenv('FLEET_TEST_CROSS_ORG'):
        external=api('/login',{'email':'external-admin@fleettrack.local','password':PASSWORD})['token']
        assert all(s['id']!=key for s in api('/admin/work-hours',token=external))
        expect_status(404,f'/admin/work-hours/{key}',change,external,method='PUT')
    # Closed start request replay must not silently open another shift.
    assert api('/phone/work-hours/start',{'id':key},driver)['ended_at']
    next_id=str(uuid.uuid4())
    api('/phone/work-hours/start',{'id':next_id},driver)
    user=next(u for u in api('/admin/users',token=admin) if u['email']==email)
    expect_status(409,f"/admin/users/{user['id']}",{'email':email,'role':'ADMIN'},admin,method='PUT')
    expect_status(409,f'/admin/work-hours/{next_id}',change,admin,method='PUT')
    api(f'/phone/work-hours/{next_id}/stop',{'endedAt':dt.datetime.now(dt.timezone.utc).isoformat()},driver)
    print('Work hours passed: concurrent start, duplicate stop, isolation, audit and interruption visibility.')

if __name__=='__main__': test_work_hours()
