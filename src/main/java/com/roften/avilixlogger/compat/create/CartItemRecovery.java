package com.roften.avilixlogger.compat.create;

import com.roften.avilixlogger.LoggerConfig;
import com.roften.avilixlogger.net.CartHistoryNetwork;
import com.roften.avilixlogger.core.*;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.nbt.*;
import net.minecraft.network.chat.*;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.LevelResource;
import java.nio.file.*;
import java.nio.channels.FileChannel;
import java.util.*;
import java.util.concurrent.*;

/** Explicit administrator disaster recovery; does not apply CartRollbackPlan or edit world blocks. */
public final class CartItemRecovery {
    private record Reissue(CartRecoveryReservations.Claim previous, UUID token, String reason) {}
    private record Preview(CartRecoveryPlan plan,UUID recipient,long expires,ItemStack stack,CompoundTag receiptItem,Reissue reissue){}
    private static final Map<UUID,Preview> PREVIEWS=new HashMap<>();
    public static void expirePreviews(long now){PreviewExpiry.prune(PREVIEWS,now,Preview::expires);}
    private static final Map<UUID,Long> REQUESTS=new HashMap<>();
    private static long nextRequest;
    private static final Map<UUID,UUID> ISSUING=new HashMap<>();
    private static final Set<UUID> BUSY=new HashSet<>();
    private static final ThreadPoolExecutor IO=new ThreadPoolExecutor(1,1,30,TimeUnit.SECONDS,new ArrayBlockingQueue<>(8),r->{var t=new Thread(r,"avilixlogger-cart-recovery");t.setDaemon(true);return t;});
    static { IO.allowCoreThreadTimeOut(true); }
    private static long generation;
    private CartItemRecovery(){}
    public static void preview(CommandSourceStack source, UUID id, long entry) {
        preview(source, id, entry, null);
    }

    public static void previewReissue(CommandSourceStack source, UUID id, long entry, String reason) {
        reason = reason.strip();
        if (reason.isEmpty() || reason.length() > 160 || reason.chars().anyMatch(Character::isISOControl)) {
            CartHistoryNetwork.error(source, "Укажите причину длиной от 1 до 160 символов.");
            return;
        }
        if (!canReissue(source)) {
            CartHistoryNetwork.error(source, "Для повторной выдачи нужны права администратора и восстановления.");
            return;
        }
        preview(source, id, entry, reason);
    }

    public static boolean canReissue(CommandSourceStack source) {
        return source.getPlayer() != null && PermissionUtil.has(source, "avilixlogger.command.admin", 2)
                && PermissionUtil.has(source, "avilixlogger.command.rollback", 2);
    }

    private static void preview(CommandSourceStack source,UUID id,long entry,String reason){
        var actor=source.getPlayer();if(actor==null)return;if(issuing(actor.getUUID())){CartHistoryNetwork.error(source,"Дождитесь завершения подтверждённой выдачи");return;}
        CartHistoryNetwork.progress(source,"Читаю снимок и собираю сохранённое состояние штуковины…");long token=++nextRequest;PREVIEWS.remove(actor.getUUID());REQUESTS.put(actor.getUUID(),token);
        var storage=LoggerRuntime.storage(source.getLevel());var registries=source.getServer().registryAccess();long request=generation;
        var claimPath = claimPath(source, id);
        boolean queued=submit(source,()->{try{
            var previous = CartRecoveryReservations.latest(claimPath, id);
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);
            if ((entry <= 0 || previous != null) && (!AsyncLogProcessor.awaitIdle(deadline) || !storage.awaitVisible(deadline))) {
                throw new IllegalStateException("Журнал ещё не подтверждён. Повторите запрос");
            }
            String previousStatus = previous == null ? "" : reservationSummary(storage, id, previous);
            if (previous != null && reason == null) {
                throw new IllegalStateException(previousStatus + " Для повторной выдачи администратор может использовать /log cart reissue <UUID> <entry> <причина>.");
            }
            if (previous == null && reason != null) throw new IllegalStateException("Резерв отсутствует. Используйте обычное восстановление.");
            var reissue = reason == null ? null : new Reissue(previous, UUID.randomUUID(), reason);
            var plan=CartRecoveryPlan.prepare(storage,id,entry,registries);
            var stack=ItemStack.CODEC.parse(registries.createSerializationContext(NbtOps.INSTANCE),plan.item()).getOrThrow();
            if(stack.isEmpty()||stack.getCount()!=1||!id.equals(CreateCartAudit.itemId(stack)))throw new IllegalStateException("Предмет не прочитан полностью");
            if(com.simibubi.create.content.contraptions.data.ContraptionPickupLimiting.isTooLargeForPickup(plan.item()))throw new IllegalStateException("Штуковина превышает размер предмета, разрешённый Create");
            var contents=CartRecoveryContents.validate(plan.item(),registries);
            var receiptItem=plan.item().copy();
            source.getServer().execute(()->{if(request!=generation||!Objects.equals(REQUESTS.get(actor.getUUID()),token))return;REQUESTS.remove(actor.getUUID());try{
                if(!authorized(actor) || reissue != null && !canReissue(source))throw new IllegalStateException("Авторизация или права изменились");
                absent(source,id);if(actor.getInventory().getFreeSlot()<0)throw new IllegalStateException("Освободите слот инвентаря");
                PREVIEWS.put(actor.getUUID(),new Preview(plan,actor.getUUID(),System.currentTimeMillis()+120000,stack,receiptItem,reissue));
                String message="Вернуть штуковину в предмет: "+id+"; entry="+plan.entry()+" ("+plan.side()+"), "+java.time.Instant.ofEpochMilli(plan.timestamp())+", блоков: "+plan.blocks()+". Получатель: "+actor.getGameProfile().getName()+". Основа: снимок entry="+plan.snapshotEntry()+", применено изменений состояния: "+plan.changes()+". Хранилищ предметов: "+contents.itemStorages()+", предметов: "+contents.items()+"; баков: "+contents.fluidStorages()+", жидкости: "+contents.fluidAmount()+" mB. Восстанавливается состояние по записанной истории до выбранной строки; незаписанные изменения восстановить невозможно. Мир и действия штуковины не откатываются. Проверены загруженные конструкции/дропы и онлайн-инвентари; проверьте, что оригинал не остался в выгруженном чанке или хранилище.";
                if (reissue == null) {
                    CartHistoryNetwork.confirm(source, message, "log cart confirm-recovery " + id + " " + plan.entry());
                } else {
                    CartHistoryNetwork.confirm(source, previousStatus + "\nПовторная выдача. Причина: "
                            + reissue.reason + "\n" + message + "\nПодтвердите, только если проверили отсутствие оригинала.",
                            "log cart confirm-reissue " + id + " " + plan.entry() + " " + reissue.token);
                }
            }catch(Exception e){error(source,e);}});
        }catch(Exception e){source.getServer().execute(()->{if(Objects.equals(REQUESTS.get(actor.getUUID()),token)){REQUESTS.remove(actor.getUUID());error(source,e);}});}});
        if(!queued)REQUESTS.remove(actor.getUUID());
    }
    public static void confirm(CommandSourceStack source,UUID expectedId,long expectedEntry){
        confirm(source, expectedId, expectedEntry, null);
    }

    public static void confirm(CommandSourceStack source,UUID expectedId,long expectedEntry,UUID token){
        var actor=source.getPlayer();if(actor==null)return;var p=PREVIEWS.get(actor.getUUID());
        if(p!=null&&(!p.plan.id().equals(expectedId)||p.plan.entry()!=expectedEntry
                || !Objects.equals(p.reissue == null ? null : p.reissue.token, token))){com.roften.avilixlogger.net.CartHistoryNetwork.error(source,"Выбранный предпросмотр заменён. Запросите его снова");return;}
        PREVIEWS.remove(actor.getUUID());
        if(p==null||p.expires<System.currentTimeMillis()){com.roften.avilixlogger.net.CartHistoryNetwork.error(source,"Предпросмотр восстановления отсутствует или истёк");return;}
        if(!authorized(actor)||p.reissue!=null&&!canReissue(source)){CartHistoryNetwork.error(source,"Нет авторизации или права восстановления");return;}
        if(!BUSY.add(p.plan.id())){com.roften.avilixlogger.net.CartHistoryNetwork.error(source,"Эта штуковина уже восстанавливается");return;}
        try{absent(source,p.plan.id());if(actor.getInventory().getFreeSlot()<0)throw new IllegalStateException("Нет свободного слота");}
        catch(Exception e){BUSY.remove(p.plan.id());ISSUING.remove(actor.getUUID());error(source,e);return;}
        ISSUING.put(actor.getUUID(),p.plan.id());CartHistoryNetwork.progress(source,"Подтверждение принято. Резервирую восстановление и выдаю предмет…");
        var claim=claimPath(source,p.plan.id());long request=generation;
        if(!submit(source,()->{try{
            if (p.reissue == null) reserve(claim,p.plan,p.recipient);
            else CartRecoveryReservations.reserveReissue(claim,p.plan.id(),p.reissue.previous,p.plan.entry(),
                    p.recipient,p.reissue.token,p.reissue.reason);
            source.getServer().execute(()->{try{
                if(request!=generation||!authorized(actor)||p.reissue!=null&&!canReissue(source))throw new IllegalStateException("Сессия завершена; резерв сохранён, выдача не выполнена");
                absent(source,p.plan.id());int slot=actor.getInventory().getFreeSlot();if(slot<0)throw new IllegalStateException("Нет места; резерв сохранён");
                // One server-thread slot write. Never drop the recovered item on the ground.
                CaptureCoverage.unrecordedMutation();
                actor.getInventory().setItem(slot,p.stack);actor.getInventory().setChanged();actor.containerMenu.broadcastChanges();
                try{var row=new LogEntry();row.ts=System.currentTimeMillis();row.type=ActionType.CART_ROLLBACK;row.actorUuid=actor.getUUID();row.actorName=actor.getGameProfile().getName();
                row.source=CartAuditContext.prefix(p.plan.id())+"recover_item:"+p.plan.entry();row.dim=actor.level().dimension().location().toString();row.x=actor.blockPosition().getX();row.y=actor.blockPosition().getY();row.z=actor.blockPosition().getZ();
                var receipt=new CompoundTag();receipt.putInt("Format",1);receipt.putString("Form","item");receipt.put("Item",p.receiptItem);receipt.putUUID("Holder",actor.getUUID());receipt.putString("Dimension",row.dim);
                row.extra="item_recovery; entry="+p.plan.entry()+"; side="+p.plan.side()+"; snapshot="+p.plan.snapshotEntry()+"; state_changes="+p.plan.changes()+"; world_changes=0";
                if (p.reissue != null) {
                    receipt.putUUID("Attempt", p.reissue.token);
                    receipt.putString("Reason", p.reissue.reason);
                    row.extra += "; reissue; reason=" + p.reissue.reason;
                }
                row.deferSnapshot(LogEntry.SnapshotField.BE_AFTER,receipt);
                LogIdGenerator.ensure(row);
                LoggerRuntime.storage(actor.serverLevel()).append(row);
                }catch(Exception journalError){CreateCartAudit.failed("delivered recovery receipt",journalError);CartHistoryNetwork.notice(source,"Предмет уже выдан; не удалось записать квитанцию. Повторная выдача заблокирована резервом.");}
                CartHistoryNetwork.done(source,"Штуковина выдана в свободный слот. entry="+p.plan.entry()+". Блоки мира и действия не откатывались.");
            }catch(Exception e){error(source,e);}finally{BUSY.remove(p.plan.id());ISSUING.remove(actor.getUUID());}});
        }catch(Exception e){source.getServer().execute(()->{BUSY.remove(p.plan.id());ISSUING.remove(actor.getUUID());error(source,e);});}})){BUSY.remove(p.plan.id());ISSUING.remove(actor.getUUID());}
    }
    private static Path claimPath(CommandSourceStack source, UUID id) {
        return source.getServer().getWorldPath(LevelResource.ROOT).resolve("data/avilix-cart-recovery/" + id + ".nbt");
    }

    private static String reservationSummary(LogStorage storage, UUID id, CartRecoveryReservations.Claim claim) {
        var query = new LogQuery();
        query.dim = "*";
        query.type = ActionType.CART_ROLLBACK;
        query.sourcePrefix = CartAuditContext.prefix(id) + "recover_item:" + claim.entry();
        query.limit = 64;
        query.requireDetails = true;
        query.debugSource = "cart_recovery_reservation";
        String receipt = "Результат предыдущей выдачи неизвестен.";
        for (var row : storage.query(query)) {
            if (!query.sourcePrefix.equals(row.source)) continue;
            var evidence = NbtSerde.fromSnbt(row.beAfter);
            if (evidence == null || !evidence.hasUUID("Holder") || !claim.recipient().equals(evidence.getUUID("Holder"))) continue;
            String attempt = evidence.hasUUID("Attempt") ? evidence.getUUID("Attempt").toString() : "";
            if (!claim.attempt().equals(attempt)) continue;
            receipt = "Запись о выдаче #" + row.id + " от " + java.time.Instant.ofEpochMilli(row.ts) + ".";
            break;
        }
        return "Резерв #" + claim.sequence() + " · источник #" + claim.entry() + " · получатель " + claim.recipient()
                + (claim.reason().isBlank() ? "" : " · причина " + claim.reason()) + ". " + receipt;
    }

    private static boolean authorized(ServerPlayer player){return CreateSupport.available()&&LoggerConfig.isEnabled()&&player.getServer()!=null&&player.getServer().getPlayerList().getPlayer(player.getUUID())==player&&PermissionUtil.has(player.createCommandSourceStack(),"avilixlogger.command.rollback",2);}
    private static void absent(CommandSourceStack source,UUID id){
        if(CartRollbackCoordinator.busy()||RollbackCoordinator.hasActiveRollback()||CartAuditContext.rollbackActive)throw new IllegalStateException("Дождитесь завершения текущего отката");
        if(CreateCartAudit.loaded(id)!=null||!CartItemTracker.loaded(id).isEmpty())throw new IllegalStateException("Оригинал найден среди загруженных конструкций/предметов; копия не выдана");
        for(var player:source.getServer().getPlayerList().getPlayers()){
            for(var inv:List.of(player.getInventory(),player.getEnderChestInventory()))for(int i=0;i<inv.getContainerSize();i++)if(id.equals(CreateCartAudit.itemId(inv.getItem(i))))throw new IllegalStateException("Предмет найден у "+player.getGameProfile().getName());
            if(id.equals(CreateCartAudit.itemId(player.containerMenu.getCarried())))throw new IllegalStateException("Предмет находится на курсоре игрока");
        }
    }
    private static void reserve(Path path,CartRecoveryPlan plan,UUID target)throws Exception{
        Files.createDirectories(path.getParent());var tag=new CompoundTag();tag.putUUID("Id",plan.id());tag.putUUID("Recipient",target);tag.putLong("Entry",plan.entry());tag.putString("Side",plan.side());
        try(var channel=FileChannel.open(path,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE)){
            var bytes=new java.io.ByteArrayOutputStream();NbtIo.writeCompressed(tag,bytes);var data=java.nio.ByteBuffer.wrap(bytes.toByteArray());while(data.hasRemaining())channel.write(data);channel.force(true);
        }catch(FileAlreadyExistsException e){throw new IllegalStateException("Восстановление этого ID уже выполнено или зарезервировано. Повторная выдача требует проверки администратором");}
    }
    private static boolean submit(CommandSourceStack source,Runnable action){if(!LoggerConfig.isEnabled()){CartHistoryNetwork.error(source,"Logger не авторизован");return false;}try{IO.execute(action);return true;}catch(RejectedExecutionException e){CartHistoryNetwork.error(source,"Очередь восстановления занята");return false;}}
    private static void error(CommandSourceStack source,Exception e){source.getServer().execute(()->com.roften.avilixlogger.net.CartHistoryNetwork.error(source,"Восстановление штуковины: "+e.getMessage()));}
    public static boolean issuing(UUID actor){return ISSUING.containsKey(actor);}
    public static String status(UUID actor){
        if(issuing(actor))return "Восстановление штуковины: подтверждённая выдача ID="+ISSUING.get(actor)+".";
        if(REQUESTS.containsKey(actor))return "Восстановление штуковины: собирается предпросмотр состояния.";
        var p=PREVIEWS.get(actor);if(p!=null&&p.expires>=System.currentTimeMillis())return "Восстановление штуковины: ожидает подтверждения; ID="+p.plan.id()+", entry="+p.plan.entry()+".";
        return "Восстановление штуковины: нет активной операции.";
    }
    public static void cancel(CommandSourceStack source){if(source.getPlayer()!=null){PREVIEWS.remove(source.getPlayer().getUUID());REQUESTS.remove(source.getPlayer().getUUID());}}
    public static void logout(UUID actor){PREVIEWS.remove(actor);REQUESTS.remove(actor);}
    public static void stop(){generation++;PREVIEWS.clear();REQUESTS.clear();BUSY.clear();ISSUING.clear();IO.getQueue().clear();}
}
