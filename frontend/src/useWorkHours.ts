import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { fetchShiftDetails, fetchShiftPage, saveShiftAction, type ShiftAction, type ShiftCursor, type WorkHoursScope } from "./workHoursApi";

function workHoursKey({admin,token}: WorkHoursScope) {
  return ["work-hours",admin,token] as const;
}

export function useWorkHoursPage(scope: WorkHoursScope,cursor?: ShiftCursor) {
  return useQuery({
    queryKey:[...workHoursKey(scope),"page",cursor],
    queryFn:()=>fetchShiftPage(scope,cursor),
    refetchInterval:cursor ? false : 15000,
  });
}

export function useWorkHoursDetails(scope: WorkHoursScope,id: string,open: boolean,active: boolean) {
  return useQuery({
    queryKey:[...workHoursKey(scope),"details",id],
    queryFn:()=>fetchShiftDetails(scope,id),
    enabled:open,
    refetchInterval:open && active ? 15000 : false,
  });
}

export function useWorkHoursAction(scope: WorkHoursScope,onSaved: ()=>void) {
  const client=useQueryClient();
  return useMutation({
    mutationFn:(action: ShiftAction)=>saveShiftAction(scope,action),
    networkMode:"always",
    onSuccess:async()=>{
      onSaved();
      await Promise.all([client.invalidateQueries({queryKey:workHoursKey(scope)}),
        client.invalidateQueries({queryKey:["assigned-trip-history",false]})]);
    },
  });
}
