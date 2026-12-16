import {CoveCall, nativeAvailable} from '../native';

describe('native stub (module missing)', () => {
  it('rejects with E_UNAVAILABLE and subscriptions are no-ops', async () => {
    expect(nativeAvailable).toBe(false);
    await expect(CoveCall.getState()).rejects.toMatchObject({code: 'E_UNAVAILABLE'});
    await expect(CoveCall.startLocalServer('x')).rejects.toMatchObject({code: 'E_UNAVAILABLE'});
    await expect(CoveCall.setAudioRoute('speaker')).rejects.toMatchObject({code: 'E_UNAVAILABLE'});
    await expect(CoveCall.enterPictureInPicture()).rejects.toMatchObject({code: 'E_UNAVAILABLE'});
    expect(() => CoveCall.onNotice(() => {}).remove()).not.toThrow();
  });
});
