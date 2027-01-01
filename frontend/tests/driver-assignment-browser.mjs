import assert from "node:assert/strict";
import { test } from "node:test";
import { createServer } from "vite";
import { chromium } from "playwright-core";

test("vehicle assignment refreshes disabled driver choices without silently unassigning", {timeout:70_000}, async()=>{
  const server=await createServer({server:{host:"127.0.0.1",port:4186,strictPort:true}});
  await server.listen();
  let browser;
  try {
    browser=await chromium.launch({executablePath:process.env.CHROMIUM_PATH||"/usr/bin/chromium",headless:true,args:["--no-sandbox"]});
    const context=await browser.newContext({viewport:{width:1280,height:900},serviceWorkers:"block"});
    await context.addInitScript(()=>sessionStorage.setItem("fleettrack-session-v2",JSON.stringify({
      role:"ADMIN",token:"test-token",organizationId:"test-org",accountId:"1",email:"admin@example.invalid"
    })));
    const page=await context.newPage();page.setDefaultTimeout(10_000);
    const errors=[], writes=[];
    page.on("pageerror",e=>errors.push(e.message));
    let disabled=false;
    const vehicles=[{id:"old",name:"History vehicle",driver_user_id:3}];
    await page.route("**/api/**",async route=>{
      const req=route.request(),p=new URL(req.url()).pathname;
      const response=json=>route.fulfill({status:200,json});
      if(p==="/api/vehicles")return response([]);
      if(p==="/api/analytics")return response({attempts:[]});
      if(p==="/api/admin/fleets")return response([{id:"fleet",name:"Fleet"}]);
      if(p==="/api/admin/drivers")return response([{id:2,name:"Active driver"},...(!disabled?[{id:3,name:"Soon disabled driver"}]:[])]);
      if(p==="/api/admin/vehicles")return response(vehicles);
      if(p.startsWith("/api/admin/vehicles/")&&req.method()==="PUT"){
        const body=req.postDataJSON(),id=p.split("/").at(-1);
        writes.push({id,...body});
        if(id==="new"&&body.driverUserId===3){
          disabled=true;
          return route.fulfill({status:409,contentType:"application/problem+json",body:JSON.stringify({
            detail:"Driver is no longer active. Choose an active driver or Unassigned."
          })});
        }
        const existing=vehicles.find(v=>v.id===id);
        const vehicle={id,name:body.name,driver_user_id:body.driverUserId};
        if(existing)Object.assign(existing,vehicle);else vehicles.push(vehicle);
        return route.fulfill({status:204});
      }
      return route.fulfill({status:404,body:"not mocked: "+p});
    });
    await page.goto("http://127.0.0.1:4186/");
    await page.locator(".desktop-nav").getByRole("button",{name:"Administration",exact:true}).click();
    await page.getByRole("button",{name:"Vehicles",exact:true}).click();
    await page.getByRole("heading",{name:"History vehicle"}).waitFor();
    await page.getByRole("button",{name:"Add",exact:true}).click();
    const form=page.locator("form.settings"),driver=form.getByLabel("Driver account");
    await driver.waitFor();
    await form.getByLabel("Identifier").fill("new"); await form.getByLabel("Name",{exact:true}).fill("New vehicle");
    await driver.selectOption("3"); await form.getByRole("button",{name:"Save",exact:true}).click();
    await form.getByText("Choose an active driver or Unassigned before saving.").waitFor();
    assert.equal(await driver.inputValue(),"3","A failed assignment must not choose Unassigned implicitly");
    assert.equal(await form.getByLabel("Name",{exact:true}).inputValue(),"New vehicle");
    assert.equal(await form.getByLabel("Identifier").inputValue(),"new");
    assert.equal(await form.getByRole("button",{name:"Save",exact:true}).isEnabled(),false);
    assert.equal(writes.length,1);
    await driver.selectOption("2");
    await form.getByRole("button",{name:"Save",exact:true}).click();
    await page.getByRole("heading",{name:"New vehicle"}).waitFor();
    assert.deepEqual(writes.map(r=>r.driverUserId),[3,2]);

    const old=page.locator(".admin-card").filter({has:page.getByRole("heading",{name:"History vehicle"})});
    await old.getByRole("button",{name:"Edit",exact:true}).click();
    const oldDriver=old.getByLabel("Driver account");
    await oldDriver.getByRole("option",{name:"Currently assigned driver (not active)"}).waitFor({state:"attached"});
    assert.equal(await oldDriver.inputValue(),"3");
    await old.getByLabel("Name",{exact:true}).fill("History vehicle edited");
    await old.getByRole("button",{name:"Save",exact:true}).click();
    await page.getByRole("heading",{name:"History vehicle edited"}).waitFor();
    assert.equal(writes.at(-1).driverUserId,3,"Existing disabled assignment is preserved on metadata edits");
    const edited=page.locator(".admin-card").filter({has:page.getByRole("heading",{name:"History vehicle edited"})});
    await edited.getByRole("button",{name:"Edit",exact:true}).click();
    await edited.getByLabel("Driver account").selectOption("");
    await edited.getByRole("button",{name:"Save",exact:true}).click();
    await edited.getByRole("button",{name:"Edit",exact:true}).waitFor();
    assert.equal(writes.at(-1).driverUserId,null,"Explicit unassignment remains available");
    assert.deepEqual(errors,[]);
  }finally{if(browser)await browser.close();await server.close();}
});
