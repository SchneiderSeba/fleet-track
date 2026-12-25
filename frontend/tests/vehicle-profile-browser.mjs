import assert from "node:assert/strict";
import { test } from "node:test";
import { createServer } from "vite";
import { chromium } from "playwright-core";

test("vehicle cards, technical sheet, measured comparison and maintenance through admin entrypoint", {timeout:70_000}, async()=>{
  const server=await createServer({server:{host:"127.0.0.1",port:4179,strictPort:true}});
  await server.listen();
  let browser;
  try {
    browser=await chromium.launch({executablePath:process.env.CHROMIUM_PATH||"/usr/bin/chromium",headless:true,args:["--no-sandbox"]});
    const context=await browser.newContext({viewport:{width:1280,height:900},timezoneId:"America/Los_Angeles",serviceWorkers:"block"});
    const page=await context.newPage();
    page.setDefaultTimeout(10_000);
    const errors=[];
    page.on("pageerror",error=>errors.push(error.message));
    await context.addInitScript(()=>sessionStorage.setItem("fleettrack-session-v2",JSON.stringify({
      role:"ADMIN",token:"test-token",organizationId:"test-org",accountId:"1",email:"admin@example.test"
    })));
    const vehicles=[{id:"A",name:"Truck A",registration:"A-1",make:"Fixture",model:"Alpha",fleet_id:"fleet",driver_user_id:2},{id:"B",name:"Truck B",registration:"B-1"}];
    const today="2026-12-25",recordedAt="2026-12-25T10:00:00Z";
    let profile={technical:{revision:0},today,plans:[],currentOdometer:null};
    const parts=[],readings=[],completions=[],attempts=[];
    let failStats=true,failPart=true;
    const window={from:"2026-12-25T00:00:00Z",to:"2026-12-25T12:00:00Z"};
    const reading=(km)=>({window,observedKm:km,classifiedIntervals:km==null?0:4,observedSeconds:km==null?0:40,skippedIntervals:1,containsSimulated:false});
    await page.route("**/api/**",async route=>{
      const req=route.request(),url=new URL(req.url()),p=url.pathname;
      const response=(json)=>route.fulfill({status:200,json});
      const ok=()=>route.fulfill({status:204});
      const empty=()=>response({rows:[],page:0,hasNext:false});
      if(p==="/api/vehicles") return response([]);
      if(p==="/api/analytics") return response({attempts:[]});
      if(p==="/api/admin/fleets") return response([{id:"fleet",name:"Fleet one"}]);
      if(p==="/api/admin/drivers") return response([{id:2,name:"Driver one",email:"driver@example.test"}]);
      if(p==="/api/admin/vehicles") return response(vehicles);
      if(p==="/api/admin/vehicles/A"&&req.method()==="PUT") {
        Object.assign(vehicles[0],req.postDataJSON());return ok();
      }
      if(p==="/api/admin/fleet-records/vehicles/A") return response([]);
      if(p.startsWith("/api/admin/vehicles/A/profile")) {
        const suffix=p.slice("/api/admin/vehicles/A/profile".length);
        if(req.method()==="GET"){
          if(!suffix) return response({...profile,vehicle:{...vehicles[0],fleetName:"Fleet one",driverName:"Driver one"}});
          if(suffix==="/statistics"){
            if(failStats){failStats=false;return route.fulfill({status:503,body:"unavailable"});}
            return response({timeZone:"Europe/Dublin",asOf:"2026-12-25T12:00:00Z",comparisons:["DAY","WEEK","MONTH"].map(period=>({
              period,current:reading(period==="DAY"?0:12.5),previous:reading(period==="DAY"?null:10),changeKm:period==="DAY"?null:2.5,changePercent:period==="DAY"?null:25
            }))});
          }
          if(suffix==="/parts")return response({rows:parts,page:0,hasNext:false});
          if(suffix==="/odometer")return response({rows:readings,page:0,hasNext:false});
          if(suffix==="/maintenance-history")return response({rows:completions,page:0,hasNext:false});
          return empty();
        }
        const body=req.postDataJSON(),segments=suffix.split("/"),id=segments[2];
        if(suffix==="/technical"){profile.technical={...body,revision:body.revision+1};return ok();}
        if(suffix.startsWith("/parts/")){
          attempts.push({suffix,body});
          if(!parts.some(r=>r.id===id))parts.push({id,...body,actorId:1,recordedAt});
          if(failPart){failPart=false;return route.fulfill({status:503,body:"ack lost"});}
          return ok();
        }
        if(suffix.startsWith("/odometer/")){
          profile.currentOdometer={id,...body,actorId:1,recordedAt};readings.push(profile.currentOdometer);return ok();
        }
        if(suffix.includes("/complete/")){
          assert.equal(body.odometerReadingId,profile.currentOdometer.id);
          completions.push({id:segments[4],title:"Oil service",completedOn:today,odometerKm:profile.currentOdometer.kilometres,note:body.note,actorId:1,recordedAt});
          profile.plans[0]={...profile.plans[0],revision:2,status:"UPCOMING",nextDueKm:21000};return ok();
        }
        if(suffix.startsWith("/maintenance/")){
          profile.plans=[{id,...body,revision:1,status:"UNKNOWN"}];return ok();
        }
      }
      return route.fulfill({status:404,body:"not mocked: "+p});
    });
    async function openVehicles() {
      await page.goto("http://127.0.0.1:4179/");
      await page.locator(".desktop-nav").getByRole("button",{name:"Administration",exact:true}).click();
      await page.getByRole("button",{name:"Vehicles",exact:true}).click();
      await page.getByRole("heading",{name:vehicles[0].name,exact:true}).waitFor();
    }
    await openVehicles();
    let card=page.locator(".admin-card").filter({has:page.getByRole("heading",{name:"Truck A",exact:true})});
    await card.getByRole("button",{name:"Edit",exact:true}).click();
    await card.getByLabel("Name",{exact:true}).fill("Truck A edited");
    assert.equal(await page.locator(".admin-card").filter({hasText:"Truck B"}).locator("input").count(),0);
    await card.getByRole("button",{name:"Save",exact:true}).click();
    await page.getByRole("heading",{name:"Truck A edited",exact:true}).waitFor();
    card=page.locator(".admin-card").filter({has:page.getByRole("heading",{name:"Truck A edited",exact:true})});
    await card.getByRole("button",{name:"Vehicle profile"}).click();
    await page.getByRole("heading",{name:"Technical details",exact:true}).waitFor();
    assert.match(page.url(),/#administration\/vehicles\/A$/);
    assert.equal(await page.locator(".admin-card-grid").count(),0);
    await page.getByRole("button",{name:"Retry",exact:true}).click();
    await page.getByText("12.5 km",{exact:true}).waitFor();
    await page.getByRole("button",{name:"Day",exact:true}).click();
    await page.getByText("No classified GPS",{exact:true}).waitFor();
    await page.getByText("0 km",{exact:true}).waitFor();
    await page.getByText("Percentage unavailable",{exact:true}).waitFor();
    await page.getByRole("button",{name:"Month",exact:true}).click();
    await page.getByText("+25%",{exact:true}).waitFor();
    await page.getByRole("button",{name:"Edit technical details"}).click();
    await page.getByLabel("Fuel consumption (L/h)").fill("2.5");
    await page.getByLabel("VIN / chassis").fill("SYNTHETIC VIN");
    await page.getByRole("button",{name:"Save technical details"}).click();
    await page.getByText("2.5 L/h",{exact:true}).waitFor();

    await page.getByRole("button",{name:"Record installation"}).click();
    await page.getByLabel("Part name").fill("Synthetic filter");
    await page.getByRole("button",{name:"Save installation"}).click();
    await page.getByRole("button",{name:"Retry original request"}).waitFor();
    assert.equal(await page.getByRole("button",{name:"Record installation"}).isDisabled(),true);
    // Navigate and reload without losing the request identity.
    await page.reload();
    await page.getByRole("heading",{name:"Technical details",exact:true}).waitFor();
    await page.getByRole("button",{name:"Retry original request"}).waitFor();
    await page.goBack();
    await page.getByRole("heading",{name:"Truck A edited",exact:true}).waitFor();
    assert.match(page.url(),/#administration\/vehicles$/);
    await page.locator(".admin-card").filter({hasText:"Truck A edited"}).getByRole("button",{name:"Vehicle profile"}).click();
    await page.getByRole("button",{name:"Retry original request"}).click();
    await page.getByText("Part installation saved.",{exact:true}).waitFor();
    assert.equal(parts.length,1);
    assert.deepEqual(attempts[0],attempts[1]);

    await page.getByRole("button",{name:"Add service plan"}).click();
    await page.getByLabel("Service name").fill("Oil service");
    await page.getByLabel("Repeat every (km)").fill("1000");
    await page.getByLabel("Next due odometer (km)").fill("20000");
    await page.getByRole("button",{name:"Save maintenance plan"}).click();
    await page.getByText("Mileage status unknown",{exact:true}).waitFor();
    assert.equal(await page.getByRole("button",{name:"Record service completed"}).isDisabled(),true);
    await page.getByRole("button",{name:"Record odometer"}).click();
    await page.getByLabel("Odometer (km)",{exact:true}).fill("20000");
    await page.getByLabel("Reading source / note").fill("Dashboard confirmed");
    await page.getByRole("button",{name:"Save reading"}).click();
    await page.getByText("Odometer reading saved.",{exact:true}).waitFor();
    await page.getByRole("button",{name:"Record service completed"}).click();
    await page.getByLabel("Service performed / evidence").fill("Synthetic service");
    await page.getByRole("button",{name:"Confirm completed service"}).click();
    await page.getByText("Upcoming",{exact:true}).waitFor();
    assert.equal(completions.length,1);
    await page.getByRole("button",{name:"Manage documents"}).click();
    await page.getByRole("button",{name:"Add record",exact:true}).waitFor();
    await page.setViewportSize({width:390,height:844});
    await page.locator(".mobile-topbar").getByRole("button",{name:/Switch to .* mode/}).click();
    assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth<=window.innerWidth),true);
    assert.deepEqual(errors,[]);
  } finally {await browser?.close();await server.close();}
});
