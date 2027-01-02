import assert from "node:assert/strict";
import { test } from "node:test";
import { createServer } from "vite";
import { chromium } from "playwright-core";

test("two admin editors: stale submit refreshes without restoring account or retrying", {timeout:70_000}, async()=>{
  const server=await createServer({server:{host:"127.0.0.1",port:4188,strictPort:true}});
  await server.listen();
  let browser;
  try {
    browser=await chromium.launch({executablePath:process.env.CHROMIUM_PATH||"/usr/bin/chromium",headless:true,args:["--no-sandbox"]});
    let account={id:5,name:"Fixture",email:"driver@example.test",role:"DRIVER",enabled:true,account_revision:0};
    const writes=[],errors=[];
    let failRefresh=false, staleApi=false;
    async function openEditor(token) {
      const context=await browser.newContext({viewport:{width:1280,height:900},serviceWorkers:"block"});
      await context.addInitScript(token=>sessionStorage.setItem("fleettrack-session-v2",JSON.stringify({
        role:"ADMIN",token,organizationId:"fixture",accountId:token,email:token+"@example.test"
      })),token);
      const page=await context.newPage();
      page.setDefaultTimeout(10_000);
      page.on("pageerror",error=>errors.push(error.message));
      await page.route("**/api/**",async route=>{
        const req=route.request(),p=new URL(req.url()).pathname;
        if(p==="/api/admin/users"&&req.method()==="GET"){
          if(token==="first"&&failRefresh)return route.fulfill({status:503,body:"Unavailable"});
          if(staleApi){const copy={...account};delete copy.account_revision;return route.fulfill({status:200,json:[copy]});}
          return route.fulfill({status:200,json:[account]});
        }
        if(p==="/api/admin/users/5"&&req.method()==="PUT"){
          const body=req.postDataJSON();writes.push({token,body});
          if(body.accountRevision!==account.account_revision)return route.fulfill({status:409,contentType:"application/problem+json",
            body:JSON.stringify({detail:"This account changed since you opened it."})});
          const {name,email,role,enabled}=body; account={...account,name,email,role,enabled,account_revision:account.account_revision+1};
          return route.fulfill({status:200,body:""});
        }
        if(p==="/api/admin/users/new"&&req.method()==="PUT"){
          writes.push({token,body:req.postDataJSON()});return route.fulfill({status:200,body:""});
        }
        if(p==="/api/analytics")return route.fulfill({status:200,json:{attempts:[]}});
        return route.fulfill({status:200,json:[]});
      });
      await page.goto("http://127.0.0.1:4188/");
      await page.locator(".desktop-nav").getByRole("button",{name:"Administration",exact:true}).click();
      await page.getByRole("button",{name:"Users",exact:true}).click();
      await page.getByRole("heading",{name:"Fixture",exact:true}).waitFor();
      return {page,context};
    }
    const a=await openEditor("first"),b=await openEditor("second");
    await a.page.getByRole("button",{name:"Edit",exact:true}).click();
    await b.page.getByRole("button",{name:"Edit",exact:true}).click();
    await a.page.getByLabel("Password",{exact:true}).fill("stale-secret-fixture");
    await a.page.getByLabel("Name",{exact:true}).fill("Stale name");
    await b.page.getByLabel("Email",{exact:true}).fill("updated@example.test");
    await b.page.locator("select[name=enabled]").selectOption("false");
    await b.page.getByRole("button",{name:"Save",exact:true}).click();
    await b.page.getByText("Saved.",{exact:true}).waitFor();
    assert.equal(writes[0].body.accountRevision,0);
    assert.equal(account.account_revision,1);

    // Failed refresh after conflict must disable Edit on the retained cache.
    failRefresh=true;
    await a.page.getByRole("button",{name:"Save",exact:true}).click();
    await a.page.getByText(/Refresh failed; retry the user list/).waitFor();
    assert.equal(writes[1].body.accountRevision,0);
    assert.equal(writes[1].body.enabled,true);
    assert.equal(writes[1].body.email,"driver@example.test");
    assert.equal(await a.page.getByRole("button",{name:"Save",exact:true}).count(),0);
    assert.equal(await a.page.getByRole("button",{name:"Edit",exact:true}).isEnabled(),false);
    assert.equal(account.enabled,false);
    assert.equal(writes.length,2);

    failRefresh=false;
    await a.page.getByRole("button",{name:"Retry users",exact:true}).click();
    await a.page.getByText("updated@example.test",{exact:true}).waitFor();
    await a.page.getByRole("button",{name:"Edit",exact:true}).click();
    assert.equal(await a.page.getByLabel("Email",{exact:true}).inputValue(),"updated@example.test");
    assert.equal(await a.page.locator("select[name=enabled]").inputValue(),"false");
    assert.equal(await a.page.getByLabel("Password",{exact:true}).inputValue(),"");
    await a.page.getByLabel("Name",{exact:true}).fill("Reviewed name");
    // Open the second editor before the next write, even if its list refreshes.
    await b.page.getByRole("button",{name:"Edit",exact:true}).click();
    await b.page.getByLabel("Name",{exact:true}).fill("Do not restore");
    await a.page.getByRole("button",{name:"Save",exact:true}).click();
    await a.page.getByText("Saved.",{exact:true}).waitFor();
    assert.equal(writes[2].body.accountRevision,1);
    assert.equal(account.enabled,false);

    // Another stale snapshot now exercises the successful refresh path.
    await b.page.getByRole("button",{name:"Save",exact:true}).click();
    await b.page.getByText(/Reopen the account to review its current fields/).waitFor();
    assert.equal(writes[3].body.accountRevision,1);
    assert.equal(account.name,"Reviewed name");
    assert.equal(await b.page.getByRole("button",{name:"Save",exact:true}).count(),0);
    await b.page.getByRole("heading",{name:"Reviewed name",exact:true}).waitFor();
    await b.page.getByRole("button",{name:"Edit",exact:true}).click();
    assert.equal(await b.page.getByLabel("Name",{exact:true}).inputValue(),"Reviewed name");
    await b.page.getByRole("button",{name:"Cancel",exact:true}).click();

    // New users have no existing revision.
    await a.page.getByRole("button",{name:"Add",exact:true}).click();
    await a.page.getByLabel("Email",{exact:true}).fill("new@example.test");
    await a.page.getByLabel("Password",{exact:true}).fill("synthetic-new-password");
    await a.page.getByRole("button",{name:"Save",exact:true}).click();
    await a.page.getByText("Saved.",{exact:true}).waitFor();
    assert.equal("accountRevision" in writes[4].body,false);

    // A cached/old backend response without a version cannot enable Edit.
    staleApi=true;
    await a.page.reload();
    await a.page.locator(".desktop-nav").getByRole("button",{name:"Administration",exact:true}).click();
    await a.page.getByRole("button",{name:"Users",exact:true}).click();
    await a.page.getByRole("heading",{name:"Reviewed name",exact:true}).waitFor();
    assert.equal(await a.page.getByRole("button",{name:"Edit",exact:true}).isEnabled(),false);
    assert.deepEqual(errors,[]);
  } finally { if(browser) await browser.close(); await server.close(); }
});

test("user delete requires a fresh card and exact confirmed revision", {timeout:45_000}, async()=>{
  const server=await createServer({server:{host:"127.0.0.1",port:4188,strictPort:true}});
  await server.listen();
  let browser;
  try {
    browser=await chromium.launch({executablePath:process.env.CHROMIUM_PATH||"/usr/bin/chromium",headless:true,args:["--no-sandbox"]});
    let account={id:5,name:"Fixture",email:"driver@example.test",role:"DRIVER",enabled:true,account_revision:0};
    const deletes=[],dialogs=[];
    let failRefresh=false, staleApi=false;
    const context=await browser.newContext({viewport:{width:1280,height:900},serviceWorkers:"block"});
    await context.addInitScript(()=>sessionStorage.setItem("fleettrack-session-v2",JSON.stringify({
      role:"ADMIN",token:"fixture",organizationId:"fixture",accountId:"fixture",email:"fixture@example.test"
    })));
    const page=await context.newPage();
    page.setDefaultTimeout(10_000);
    await page.route("**/api/**",async route=>{
      const req=route.request(),url=new URL(req.url());
      if(url.pathname==="/api/admin/users"&&req.method()==="GET"){
        if(failRefresh)return route.fulfill({status:503,body:"Unavailable"});
        if(!account)return route.fulfill({status:200,json:[]});
        if(staleApi){const copy={...account};delete copy.account_revision;return route.fulfill({status:200,json:[copy]});}
        return route.fulfill({status:200,json:[account]});
      }
      if(url.pathname==="/api/admin/users/5"&&req.method()==="DELETE"){
        const revision=Number(url.searchParams.get("accountRevision"));
        deletes.push(revision);
        if(revision!==account.account_revision)return route.fulfill({status:409,contentType:"application/problem+json",
          body:JSON.stringify({detail:"This account changed since you reviewed it."})});
        account=null;
        return route.fulfill({status:200,body:""});
      }
      if(url.pathname==="/api/analytics")return route.fulfill({status:200,json:{attempts:[]}});
      return route.fulfill({status:200,json:[]});
    });
    let race=true;
    page.on("dialog", async dialog=>{
      dialogs.push(dialog.message());
      if(race){
        race=false;
        account={...account,name:"Fresh identity",email:"current@example.test",account_revision:2};
      }
      await dialog.accept();
    });
    const load=async()=>{
      await page.goto("http://127.0.0.1:4188/");
      await page.locator(".desktop-nav").getByRole("button",{name:"Administration",exact:true}).click();
      await page.getByRole("button",{name:"Users",exact:true}).click();
      await page.getByRole("heading",{name:account.name,exact:true}).waitFor();
    };
    await load();

    // Another administrator changes the account while this card is displayed.
    account={...account,role:"ADMIN",enabled:false,account_revision:1};
    await page.getByRole("button",{name:"Delete",exact:true}).click();
    await page.getByText(/This account changed. Review its current fields/).waitFor();
    assert.deepEqual(deletes,[]);
    assert.deepEqual(dialogs,[]);

    // Database changes after confirmation opens; fail closed, refresh, no retry.
    await page.getByRole("button",{name:"Delete",exact:true}).click();
    await page.getByText(/Review the current user list before deleting again/).waitFor();
    assert.deepEqual(deletes,[1]);
    assert.match(dialogs[0],/DRIVER|ADMIN/);
    assert.match(dialogs[0],/Disabled/);
    await page.getByRole("heading",{name:"Fresh identity",exact:true}).waitFor();
    assert.equal(account.account_revision,2);

    // A failed refresh or legacy response cannot authorize destructive work.
    failRefresh=true;
    await page.getByRole("button",{name:"Delete",exact:true}).click();
    await page.getByText("Refresh failed; retry the user list before deleting.",{exact:true}).waitFor();
    assert.equal(await page.getByRole("button",{name:"Delete",exact:true}).isEnabled(),false);
    assert.deepEqual(deletes,[1]);
    failRefresh=false;
    staleApi=true;
    await page.getByRole("button",{name:"Retry users",exact:true}).click();
    await page.getByRole("heading",{name:"Fresh identity",exact:true}).waitFor();
    assert.equal(await page.getByRole("button",{name:"Delete",exact:true}).isEnabled(),false);
    staleApi=false;
    await load();
    await page.getByRole("button",{name:"Delete",exact:true}).click();
    await page.getByText("Deleted.",{exact:true}).waitFor();
    assert.match(dialogs[1],/Fresh identity \(current@example\.test, ADMIN, Disabled\)/);
    assert.deepEqual(deletes,[1,2]);
    assert.equal(account,null);
    assert.equal(dialogs.length,2);
  } finally { if(browser) await browser.close(); await server.close(); }
});
